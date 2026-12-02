package mychat.framework.memory

import mychat.framework.json.JsonValue
import mychat.framework.json.parseJson
import java.io.File
import kotlin.system.exitProcess

/**
 * A 侧真实数据回放：把 simplechat-real-data.json 的 6 条真实消息
 * 依次送进打标 → 窗口去重 → 组包管线，断言结构完整性与标签去重。
 *
 * 与 AChainE2ETest（假数据边界场景）互补：这条钉的是真实对话内容。
 *
 * 说明：
 *   - fixture 里同一段对话的 3 个 assistant 变体（重新生成）在生产中只保留
 *     active 那条；回放按 fixture 原样逐条送入管线，检验「变体是否并入同一标签」。
 *   - 向量用单位向量按对话分组模拟（同对话同向量），真实 embedding 的
 *     相似度由生产侧负责，本测试只钉确定性结构。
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

private fun vec(vararg xs: Float): FloatArray {
    val v = floatArrayOf(*xs)
    val norm = Math.sqrt(v.sumOf { it.toDouble() * it.toDouble() }).toFloat()
    if (norm > 0f) for (i in v.indices) v[i] = v[i] / norm
    return v
}

private data class FixtureMessage(val id: String, val role: String, val content: String)

/** 加载真实 fixture（build.sh 传 -Dmychat.repoRoot；缺省按 cwd=framework 解析）。 */
private fun loadFixture(): List<FixtureMessage> {
    val repoRoot = System.getProperty("mychat.repoRoot") ?: "../"
    val file = File("$repoRoot/android/app/src/test/resources/fixtures/simplechat-real-data.json")
    check("fixture 存在", file.exists(), file.absolutePath)
    val root = parseJson(file.readText()) as? JsonValue.Obj ?: error("fixture 根不是对象")
    val messages = root.objects("messages")
    return messages.map { m ->
        FixtureMessage(m.str("id").orEmpty(), m.str("role").orEmpty(), m.str("content").orEmpty())
    }
}

private data class ReplaySegment(val role: String, val content: String)

/** 一轮的产物。 */
private data class ReplayRoundResult(
    val decision: TagDecision,
    val recallBlock: String?,
    val windowMissed: Boolean,
    val tagId: String?,
)

/** 回放记忆库：标签表 + 消息→标签，与 TagMemoryService 的窗口去重同一逻辑。 */
private class ReplayMemory {
    private val tags = LinkedHashMap<String, TagRecord>()
    private val messageTag = HashMap<String, String>()

    fun snapshot() = tags.values.toList()

    fun tagIdsOf(ids: Collection<String>): Set<String> =
        ids.mapNotNull { messageTag[it] }.toSet()

    /** 一轮：窗口去重召回 → 打标。 */
    fun round(input: String, query: FloatArray, windowMessageIds: Set<String>): ReplayRoundResult {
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
        return ReplayRoundResult(plan.main, recallBlock, windowMissed, tagId)
    }

    fun recordMessage(messageId: String, tagId: String?) {
        if (tagId == null) return
        messageTag[messageId] = tagId
    }
}

/** 双通道组包镜像（OpenAI 多条 system / Anthropic 单串，顺序规则一致）。 */
private fun assembleOpenAi(
    systemSegments: List<String>,
    history: List<ReplaySegment>,
    lastUserBody: String,
): List<ReplaySegment> = buildList {
    systemSegments.forEach { add(ReplaySegment("system", it)) }
    addAll(history)
    add(ReplaySegment("user", lastUserBody))
}

private fun assembleAnthropic(
    systemSegments: List<String>,
    history: List<ReplaySegment>,
    lastUserBody: String,
): List<ReplaySegment> = buildList {
    add(ReplaySegment("system", systemSegments.joinToString("\n\n")))
    addAll(history)
    add(ReplaySegment("user", lastUserBody))
}

fun main() {
    replayTests()
    if (failures.isEmpty()) {
        println("PASS $passed / $passed")
        exitProcess(0)
    }
    failures.forEach { println("FAILED: $it") }
    exitProcess(1)
}

private fun replayTests() {
    val msgs = loadFixture()
    eq("fixture：6 条消息", 6, msgs.size)
    eq("fixture：1 条 user + 5 条 assistant",
        listOf("user", "assistant", "assistant", "assistant", "assistant", "assistant"),
        msgs.map { it.role })

    // 向量按对话分组：公摊对话 4 条 → (1,0,0)；VBA → (0,1,0)；跑批 → (0,0,1)
    val queries = listOf(
        vec(1f, 0f, 0f), vec(1f, 0f, 0f), vec(1f, 0f, 0f), vec(1f, 0f, 0f),
        vec(0f, 1f, 0f), vec(0f, 0f, 1f),
    )

    val memory = ReplayMemory()
    val decisions = mutableListOf<TagDecision>()
    val recallBlocks = mutableListOf<String?>()
    val windowMissed = mutableListOf<Boolean>()
    msgs.forEachIndexed { i, m ->
        val windowIds = (0 until i).map { msgs[it].id }.toSet()
        val result = memory.round(m.content, queries[i], windowIds)
        decisions += result.decision
        recallBlocks += result.recallBlock
        windowMissed += result.windowMissed
        memory.recordMessage(m.id, result.tagId)
    }

    // ── 标签提取与去重 ──
    // 轮1：纯中文句，junkOut 把「什么」换成空格 → 标签名「天津市房屋公摊 时候取消」
    eq("轮1：公摊问题建标签「天津市房屋公摊 时候取消」",
        TagDecision.Create("天津市房屋公摊 时候取消", 0f, "first"), decisions[0])
    check("轮2-4：三个 assistant 变体全部归入同一标签（去重）",
        (1..3).all { decisions[it] is TagDecision.Assign })
    check("轮2-4：归入的标签就是轮1 的标签",
        (1..3).all { (decisions[it] as TagDecision.Assign).tagId == "t0" })
    eq("轮5：VBA 回答另建标签「vba」", TagDecision.Create("vba", 0f, null), decisions[4])
    // 轮6：首个英文词是「封 IP」的 IP（早于代码块里的 python）
    eq("轮6：跑批回答另建标签「IP」", TagDecision.Create("IP", 0f, null), decisions[5])
    eq("6 条消息最终 3 个标签（3 变体并入 1）", 3, memory.snapshot().size)

    // ── 召回：全部在窗口内 → 全部窗口去重 ──
    check("轮1：记忆库为空，无召回块", recallBlocks[0] == null)
    check("轮2-6：标签都在窗口内 → 全部 window_dedup",
        (1..5).all { windowMissed[it] && recallBlocks[it] == null })

    // ── 组包结构：System → History → User，内容完整 ──
    val systemSegments = listOf("系统提示")
    val history = msgs.dropLast(1).map { ReplaySegment(it.role, it.content) }
    val lastUser = msgs.last().content
    val openAi = assembleOpenAi(systemSegments, history, lastUser)
    val anthropic = assembleAnthropic(systemSegments, history, lastUser)

    eq("组包：OpenAI 段序 system→history→user",
        listOf("system", "user", "assistant", "assistant", "assistant", "assistant", "user"),
        openAi.map { it.role })
    eq("组包：Anthropic 段序一致", openAi.map { it.role }, anthropic.map { it.role })
    eq("组包：system 段一致（拼接后逐字）",
        openAi.filter { it.role == "system" }.map { it.content }.joinToString("\n\n"),
        anthropic.first { it.role == "system" }.content)
    eq("组包：最后一条 user 一致", openAi.last().content, anthropic.last().content)
    check("组包：6 条真实内容全部进入请求",
        msgs.all { m -> openAi.any { it.content.contains(m.content) } },
        "缺失：${msgs.filter { m -> openAi.none { it.content.contains(m.content) } }.map { it.id }}")
    check("组包：公摊问题原文在历史里",
        history.any { it.content.contains("天津市房屋公摊什么时候取消") })
}
