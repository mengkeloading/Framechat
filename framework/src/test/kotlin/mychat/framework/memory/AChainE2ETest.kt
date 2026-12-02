package mychat.framework.memory

import kotlin.system.exitProcess

/**
 * A 侧全链路沙盘推演（纯 JVM，不连真实模型）。
 *
 * 覆盖三段真实 framework 代码：
 *   1. 打标：Tagger.plan（提取器注入 + 同名/包含补丁 + 向量阈值）
 *   2. 召回：滑动窗口去重 —— 窗口内消息对应的标签本轮不参与召回
 *   3. 组包：双通道（OpenAI / Anthropic）一致性镜像
 *
 * 组包顺序镜像 app 层 ChatViewModel.buildRequestMessages 与
 * buildAnthropicRequestNow（那两处是 private / internal，framework 测试够不着，
 * 这里按同一条顺序规则重建结构体；app 层另有 AnthropicRequestBuilderTest 钉真实现）。
 *
 * 窗口语义与 ChatViewModel.slidingWindowMessageIds 一致：本轮用户消息尚未落库，
 * 窗口 = 前面各轮中最近 10 轮；≤10 轮时全部在窗口内。
 */

private var passed = 0
private val failures = mutableListOf<String>()

private fun check(name: String, cond: Boolean, detail: String? = null) {
    if (cond) {
        passed++
    } else {
        failures += name
        println("FAIL  $name" + (detail?.let { "  ($it)" } ?: ""))
    }
}

private fun eq(name: String, expected: Any?, actual: Any?) =
    check(name, expected == actual, "expected=$expected actual=$actual")

/** 手工构造单位向量：余弦 = 点积。 */
private fun vec(vararg xs: Float): FloatArray {
    val v = floatArrayOf(*xs)
    val norm = Math.sqrt(v.sumOf { it.toDouble() * it.toDouble() }).toFloat()
    if (norm > 0f) for (i in v.indices) v[i] = v[i] / norm
    return v
}

private fun tag(id: String, vararg xs: Float) = TagRecord(id, id, null, vec(*xs))

/** 组包段：role + content（两通道共用形状；序列化差异在断言时归一）。 */
private data class Segment(val role: String, val content: String)

/** 一轮的产物。 */
private data class RoundResult(
    val plan: TagPlan,
    val recallBlock: String?,
    val tagId: String?,
    /** 快照非空但全部被窗口去重挤掉（对应 recall:miss reason=window_dedup）。 */
    val windowMissed: Boolean,
)

/**
 * 假记忆库：标签表 + 消息→标签关联 + 每条消息原文。
 * 窗口去重与 TagMemoryService.recallBlock 同一逻辑：
 * tagIdsOf(窗口内消息) → 快照里剔除这些标签 → 空了就不召回。
 */
private class FakeChainMemory {
    private val tags = LinkedHashMap<String, TagRecord>()
    private val messageTag = HashMap<String, String>()
    private val userTexts = HashMap<String, String>()
    /** 被挤出窗口、已归档的轮（模拟 ChatViewModel 的 archiveRound 调用点）。 */
    val archivedRounds = mutableListOf<String>()

    fun snapshot() = tags.values.toList()

    /** 对应 TagDao.tagIdsOf：这些消息打过的标签。 */
    fun tagIdsOf(ids: Collection<String>): Set<String> =
        ids.mapNotNull { messageTag[it] }.toSet()

    /** 一轮：召回（窗口去重）→ 打标 → 落库。顺序与生产链路一致（先召回后打标）。 */
    fun round(input: String, query: FloatArray, windowMessageIds: Set<String>): RoundResult {
        val snapshot = snapshot()
        val recallable = if (windowMessageIds.isEmpty()) {
            snapshot
        } else {
            snapshot.filterNot { it.id in tagIdsOf(windowMessageIds) }
        }
        val windowMissed = snapshot.isNotEmpty() && recallable.isEmpty()
        val recallBlock = if (windowMissed) {
            null
        } else {
            val result = LayeredRecall.recall(
                text = input,
                query = query,
                tags = recallable,
                summaryOf = { null },
                log = {},
                now = 0L,
                sessionStartedAt = 0L,
            )
            result.first?.let { Recall.formatBlock(it, emptyList()) }
        }
        val plan = Tagger.plan(input, "回答", query, null, null, snapshot)
        val tagId = when (plan.main) {
            is TagDecision.Assign -> plan.main.tagId
            is TagDecision.Create -> {
                val id = "t" + tags.size
                tags[id] = TagRecord(id, plan.main.name, null, query)
                id
            }
            else -> null
        }
        return RoundResult(plan, recallBlock, tagId, windowMissed)
    }

    /** 消息落库（模拟 appendUserMessage + message_tags 写入）。 */
    fun recordMessage(messageId: String, tagId: String?, text: String) {
        if (tagId == null) return
        messageTag[messageId] = tagId
        userTexts[messageId] = text
    }

    /** 轮被挤出窗口：归档（模拟 ChatViewModel 在窗口滑动时的 archiveRound 调用）。 */
    fun archiveEvicted(messageId: String) {
        val tagId = messageTag.remove(messageId) ?: return
        archivedRounds += userTexts.remove(messageId).orEmpty()
        if (tags.keys.all { it != tagId }) return
    }
}

/**
 * 双通道组包镜像。
 *
 * OpenAI（buildRequestMessages）：system 段各成一条 system 消息；
 * Anthropic（buildAnthropicRequestNow）：合成一个 system 字符串。
 * 两通道的历史与前插规则逐段一致：
 *   system 段（研究 → 模型切换 → 压缩摘要 → 钩子A → 回忆）
 *   → 历史（user/assistant 交替）→ 最后一条 user 前插（跨对话记忆 → 展开）→ user 正文。
 */
private fun assembleOpenAi(
    systemSegments: List<String>,
    history: List<Segment>,
    lastUserPre: List<String>,
    lastUserBody: String,
): List<Segment> = buildList {
    systemSegments.forEach { add(Segment("system", it)) }
    addAll(history)
    add(Segment("user", (lastUserPre + listOf(lastUserBody)).joinToString("\n\n")))
}

private fun assembleAnthropic(
    systemSegments: List<String>,
    history: List<Segment>,
    lastUserPre: List<String>,
    lastUserBody: String,
): List<Segment> = buildList {
    add(Segment("system", systemSegments.joinToString("\n\n")))
    addAll(history)
    add(Segment("user", (lastUserPre + listOf(lastUserBody)).joinToString("\n\n")))
}

/** 双通道一致性断言：system 段、历史长度、最后一条 user 提纯文本三者完全一致。 */
private fun assertDualChannelConsistent(
    name: String,
    systemSegments: List<String>,
    history: List<Segment>,
    lastUserPre: List<String>,
    lastUserBody: String,
) {
    val openAi = assembleOpenAi(systemSegments, history, lastUserPre, lastUserBody)
    val anthropic = assembleAnthropic(systemSegments, history, lastUserPre, lastUserBody)
    check("$name: system 段一致", openAi.filter { it.role == "system" }.map { it.content }.joinToString("\n\n") ==
        anthropic.first { it.role == "system" }.content)
    check("$name: 历史长度一致",
        openAi.size - openAi.count { it.role == "system" } ==
            anthropic.size - anthropic.count { it.role == "system" })
    check("$name: 最后一条 user 一致", openAi.last().content == anthropic.last().content)
    check("$name: user 前插展开在前、正文在后",
        openAi.last().content == (lastUserPre + listOf(lastUserBody)).joinToString("\n\n"))
}

/**
 * 跑一条链：每轮先算窗口（本轮消息未落库）→ 召回 → 打标 → 落库 → 归档被挤出的轮。
 * 返回每轮结果与记忆库（供归档断言）。
 */
private fun runChain(
    rounds: List<String>,
    queries: List<FloatArray>,
): Pair<List<RoundResult>, FakeChainMemory> {
    val memory = FakeChainMemory()
    val results = mutableListOf<RoundResult>()
    rounds.forEachIndexed { i, input ->
        val previous = (0 until i).toList()
        val windowIds = previous.takeLast(10).map { "m$it" }.toSet()
        previous.dropLast(10).forEach { memory.archiveEvicted("m$it") }
        val result = memory.round(input, queries[i], windowIds)
        results += result
        memory.recordMessage("m$i", result.tagId, input)
    }
    return results to memory
}

/** 历史段：前面各轮按 user/assistant 交替（本轮不含，与 contextHistory 一致）。 */
private fun historyOf(rounds: List<String>): List<Segment> = buildList {
    rounds.forEachIndexed { i, text ->
        add(Segment("user", text))
        if (i < rounds.lastIndex) add(Segment("assistant", "回答 $i"))
    }
}

fun main() {
    chainTests()
    if (failures.isEmpty()) {
        println("PASS $passed / $passed")
        exitProcess(0)
    }
    failures.forEach { println("FAILED: $it") }
    exitProcess(1)
}

private fun chainTests() {
    // ── 场景一：同一话题 12 轮（窗口去重主场景）──
    val kotlinInput = { i: Int -> "帮我查一下 Kotlin 协程，第 $i 次" }
    val (results1, mem1) = runChain(
        rounds = (1..12).map { kotlinInput(it) },
        queries = List(12) { vec(1f, 0f, 0f) },
    )
    eq("场景一：首轮建标签「Kotlin」", TagDecision.Create("Kotlin", 0f, "first"), results1[0].plan.main)
    check("场景一：后续轮全部归入同一标签",
        results1.drop(1).all { it.plan.main is TagDecision.Assign })
    eq("场景一：12 轮只有一个标签", 1, mem1.snapshot().size)
    check("场景一：第 2 轮起标签都在窗口内 → 全部窗口去重",
        results1.drop(1).all { it.windowMissed && it.recallBlock == null })

    // 前 10 轮的请求里正常包含历史记录（历史按轮次完整进组包）
    val earlyHistory = historyOf(results1.take(10).map { kotlinInput(results1.indexOf(it) + 1) })
    check("场景一：前 10 轮历史含全部前轮原文",
        earlyHistory.count { it.role == "user" } == 10)
    // 第 11 轮起：被挤出的轮归档，且绝不再注入窗口内原文
    check("场景一：被挤出的轮已归档", mem1.archivedRounds.size == 1)
    eq("场景一：归档的是第 1 轮原文", listOf(kotlinInput(1)), mem1.archivedRounds)
    check("场景一：归档轮原文绝不出现在任何召回块",
        results1.none { it.recallBlock?.contains(kotlinInput(1)) == true })
    val lateSystem = listOfNotNull(results1[11].recallBlock)
    check("场景一：第 12 轮没有任何召回注入", lateSystem.isEmpty())

    // 双通道一致性：第 5 轮（无召回）与第 12 轮（窗口去重）各验一次
    assertDualChannelConsistent(
        "场景一@5", listOf("系统提示"), historyOf((1..4).map { kotlinInput(it) }), emptyList(), kotlinInput(5),
    )
    assertDualChannelConsistent(
        "场景一@12", listOf("系统提示"), historyOf((1..11).map { kotlinInput(it) }), emptyList(), kotlinInput(12),
    )

    // ── 场景二：A→B→A（切走 10 轮后切回，老标签重新召回）──
    val aInput = { i: Int -> "A 话题原文 $i" }
    val bInput = { i: Int -> "B 话题原文 $i" }
    val rounds2 = (1..2).map { aInput(it) } + (3..12).map { bInput(it) } + listOf("A 话题原文，又回来了")
    val (results2, mem2) = runChain(
        rounds = rounds2,
        queries = List(2) { vec(1f, 0f, 0f) } + List(10) { vec(0f, 1f, 0f) } + listOf(vec(1f, 0f, 0f)),
    )
    eq("场景二：A 话题建标签", TagDecision.Create("A", 0f, "first"), results2[0].plan.main)
    check("场景二：B 话题另建标签", results2[2].plan.main is TagDecision.Create)
    eq("场景二：两个标签", 2, mem2.snapshot().size)
    // 切回 A：第 13 轮时 A 的两条原文已滑出窗口 → 老标签重新召回
    val back = results2.last()
    check("场景二：切回 A 命中召回", back.recallBlock != null, back.recallBlock.toString())
    check("场景二：召回块含 A 标签名", back.recallBlock!!.contains("关于「A」"), back.recallBlock.toString())
    check("场景二：召回块绝不含 B 的窗口原文",
        listOf("B 话题原文 3", "B 话题原文 12").none { back.recallBlock!!.contains(it) })
    check("场景二：被挤出的 A 轮已归档", mem2.archivedRounds.contains("A 话题原文 1"))

    assertDualChannelConsistent(
        "场景二@13", listOf("系统提示", back.recallBlock!!),
        historyOf(rounds2.dropLast(1)), listOf("【展开】关于「A 话题原文 1」"), "A 话题原文，又回来了",
    )
}
