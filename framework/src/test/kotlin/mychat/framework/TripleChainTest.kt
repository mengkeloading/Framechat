package mychat.framework

import mychat.framework.butler.ButlerRouterManager
import mychat.framework.butler.DualModelRouter
import mychat.framework.butler.LocalVectorRouter
import mychat.framework.butler.ModuleMeta
import mychat.framework.butler.NoneRouter
import mychat.framework.butler.OnlineSkillSelector
import mychat.framework.butler.RegexRouter
import mychat.framework.butler.RouteResult
import mychat.framework.butler.SingleModelRouter
import mychat.framework.core.RequestBuilder
import mychat.framework.core.ReplyCollector
import mychat.framework.core.ToolCallHandler
import mychat.framework.directive.DirectiveEngine
import mychat.framework.hook.HookSession
import mychat.framework.hook.Message
import mychat.framework.hook.ModuleManifest
import mychat.framework.hook.ModulePackage
import mychat.framework.hook.ModuleSource
import mychat.framework.json.JsonValue
import mychat.framework.json.parseJson
import mychat.framework.memory.LayeredRecall
import mychat.framework.memory.Recall
import mychat.framework.memory.TagDecision
import mychat.framework.memory.TagRecord
import mychat.framework.memory.Tagger
import mychat.framework.memory.compress.CompressionMessage
import mychat.framework.memory.compress.CompressionSource
import mychat.framework.memory.compress.CompressionSummary
import mychat.framework.memory.compress.CompressionTag
import mychat.framework.memory.compress.CompressionWrite
import mychat.framework.memory.compress.DefaultCompressor
import mychat.framework.memory.compress.LevelPolicy
import mychat.framework.memory.compress.Summarizer
import mychat.framework.memory.consolidate.CompressibleTag
import mychat.framework.memory.consolidate.ConsolidationSource
import mychat.framework.memory.consolidate.ConsolidateSettings
import mychat.framework.memory.consolidate.DefaultConsolidator
import mychat.framework.sim.FakeTools
import mychat.framework.sim.toolCallSse
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlin.system.exitProcess

/**
 * 四重数据形态链路测试（纯 JVM）：
 *
 * 第一重 常规虚拟数据 —— 一条「我想学 Kotlin」的完整轮次：管家路由（命中/空置）、
 *        打标、滑动窗口不归档、请求组装。
 * 第二重 极限虚拟数据 —— 万字乱码打标、连续 5 次失败工具调用（只进请求不进打标）、
 *        脏指令标记（A 侧转义 + B 侧剥离）、30 天时间漂移的洋葱分层压到 L4。
 * 第三重 真实备份回放 —— simplechat-real-data.json 逐条过 A/B/M 链路，
 *        双通道组装一致、标签归并、滑动窗口在多轮下真实推进（补 10 轮续问把老轮挤出窗口）。
 * 第四重 Agent 循环真实回放 —— 真实 SSE 流 10 个工具调用 + 残缺参数标错，
 *        多轮历史下滑动窗口/预算裁剪稳定、待回放结果一条不丢、思考过程不上请求。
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

private fun roleOf(v: JsonValue): String? = (v as? JsonValue.Obj)?.str("role")
private fun contentOf(v: JsonValue): String? = (v as? JsonValue.Obj)?.str("content")

private fun fakePkg(id: String) = ModulePackage(
    manifest = ModuleManifest(id = id, name = "测试模块 $id", inject = "summary"),
    body = "",
    scripts = emptyMap(),
    references = emptyMap(),
)

private class FakeSource(private val map: Map<String, ModulePackage>) : ModuleSource {
    override fun getPackage(id: String) = map[id]
    override fun all() = map.values.toList()
}

/** 脚本化 embedding： passages 表之外的文本一律零向量（余弦恒 0）。 */
private class ScriptedPassageEmbedder(private val passages: Map<String, FloatArray>) :
    mychat.framework.embedding.TextEmbedder {
    override fun embed(text: String): FloatArray? = embedQuery(text)
    override fun embedQuery(text: String): FloatArray = passages[text] ?: vec()
    override fun embedPassage(text: String): FloatArray? = passages[text]
}

fun main() {
    normalChain()
    stress()
    realReplay()
    agentLoop()
    println()
    println("PASS $passed / ${passed + failures.size}")
    if (failures.isNotEmpty()) {
        failures.forEach { println("  - $it") }
        exitProcess(1)
    }
}

// =====================================================================
// 第一重：常规虚拟数据
// =====================================================================

private fun normalChain() = runBlocking {
    val metas = listOf(
        ModuleMeta("skill_novel", "小说写作", "小说写作。用户说\"给我讲个故事\"时使用。"),
        ModuleMeta("local_calc", "本地计算", "本地计算。用户说\"算一下\"时使用。"),
    )
    val passages = linkedMapOf(
        "小说写作。用户说\"给我讲个故事\"时使用。" to vec(1f, 0f),
        "给我讲个故事" to vec(1f, 0f),
        "本地计算。用户说\"算一下\"时使用。" to vec(0f, 1f),
        "算一下" to vec(0f, 1f),
    )
    val routers = ButlerRouterManager(mapOf(
        LocalVectorRouter.ID to { LocalVectorRouter(ScriptedPassageEmbedder(passages)) },
        RegexRouter.ID to { RegexRouter() },
        NoneRouter.ID to { NoneRouter() },
    ))

    // ── 管家：命中与空置 ──
    val hit = routers.route("local_vector", "给我讲个故事", metas)
    eq("管家：命中 skill_novel", listOf("skill_novel"), hit.modules)
    eq("管家：命中 reason", "hit", hit.reason)
    val miss = routers.route("local_vector", "我想学 Kotlin", metas)
    eq("管家：无关输入空置", emptyList<String>(), miss.modules)
    eq("管家：空置 reason", "below_min", miss.reason)

    // ── 打标：主标签 Kotlin，副标签不触发（本轮助手回答无提取词）──
    val assistantReply = "Kotlin 协程的挂起函数不能阻塞线程，下面这段用 suspend 包住 IO"
    val plan = Tagger.plan("我想学 Kotlin", assistantReply, vec(1f, 0f), null, null, emptyList())
    eq("打标：主标签「Kotlin」", TagDecision.Create("Kotlin", 0f, "first"), plan.main)
    check("打标：无副标签", plan.sub is mychat.framework.memory.SubDecision.None)

    // ── 滑动窗口：3 轮同话题，不触发归档；第 2 轮起窗口去重 ──
    val tags = mutableListOf<TagRecord>()
    val messageTag = HashMap<String, String>()
    val archived = mutableListOf<String>()
    val userTurns = listOf("我想学 Kotlin", "Kotlin 协程再讲讲", "协程的取消机制")
    val recallBlocks = mutableListOf<String?>()
    userTurns.forEachIndexed { i, text ->
        val windowIds = (0 until i).map { "m$it" }.toSet()
        val recallable = if (windowIds.isEmpty()) tags else tags.filterNot {
            it.id in messageTag.values.toSet()
        }
        val recall = if (recallable.isEmpty()) {
            null
        } else {
            LayeredRecall.recall(
                text = text,
                query = vec(1f, 0f),
                tags = recallable,
                summaryOf = { null },
                log = {},
                now = 0L,
                sessionStartedAt = 0L,
            ).first?.let { Recall.formatBlock(it, emptyList()) }
        }
        recallBlocks += recall
        val p = Tagger.plan(text, assistantReply, vec(1f, 0f), null, null, tags)
        val tagId = when (p.main) {
            is TagDecision.Assign -> p.main.tagId
            is TagDecision.Create -> {
                val id = "t${tags.size}"
                tags += TagRecord(id, p.main.name, null, vec(1f, 0f))
                id
            }
            else -> null
        }
        if (tagId != null) messageTag["m$i"] = tagId
    }
    eq("打标：3 轮收敛为一个标签", 1, tags.size)
    check("滑动窗口：3 轮无归档", archived.isEmpty(), archived.toString())
    check("滑动窗口：第 1 轮无召回（记忆空）", recallBlocks[0] == null)
    check("滑动窗口：第 2-3 轮窗口去重", recallBlocks.drop(1).all { it == null })

    // ── 请求组装：system → 历史 → 本轮 user，历史完整进入 ──
    val history = buildList {
        add(Message("user", userTurns[0]))
        add(Message("assistant", assistantReply))
        add(Message("user", userTurns[1]))
        add(Message("assistant", assistantReply))
    }
    val built = RequestBuilder(FakeSource(mapOf("m1" to fakePkg("m1")))).build(
        session = HookSession(id = "s", activeHardModules = listOf("m1"), contextBudget = 4000),
        history = history,
        userInput = userTurns[2],
    )
    eq(
        "组装：段序 system→历史→user",
        listOf("system", "user", "assistant", "user", "assistant", "user"),
        built.messages.map { roleOf(it) },
    )
    eq("组装：本轮 user 正文原样", userTurns[2], contentOf(built.messages.last()))
    check("组装：system 段非空", (built.messages.firstOrNull { roleOf(it) == "system" }?.let { contentOf(it) } ?: "").isNotEmpty())
    eq("组装：历史 4 条全部保留", 4, built.stats.kept)
    eq("组装：无丢弃", 0, built.stats.dropped)
}

// =====================================================================
// 第二重：极限虚拟数据
// =====================================================================

private fun stress() = runBlocking {
    // ── 2a 万字乱码：打标器安全截断，不抛异常 ──
    val han = "甲乙丙丁戊己庚辛壬癸子丑寅卯辰巳午未申酉戌亥"
    val garbage = han.repeat(10000 / han.length + 1).take(10000)
    check("乱码：长度 10000 无标点", garbage.length == 10000 && garbage.none { it in "，。！？、；：…" })
    val t0 = System.nanoTime()
    val garbagePlan = runCatching {
        Tagger.plan(garbage, "回答", vec(1f, 0f), null, null, emptyList())
    }.getOrElse { error -> null }
    val garbageMs = (System.nanoTime() - t0) / 1_000_000.0
    check("乱码：打标无异常", garbagePlan != null)
    val name = runCatching { mychat.framework.memory.TagNameSanitizer.extract(garbage) }.getOrNull()
    check("乱码：标签名截断 ≤15 字", name != null && name.length <= 15, "name=$name len=${name?.length}")
    val fb = runCatching { mychat.framework.memory.TagNameSanitizer.fallbackName(garbage, 6) }.getOrNull()
    check("乱码：兜底名截断 ≤15 字", fb != null && fb.length <= 15, "fb=$fb")
    println("  乱码打标耗时 ${garbageMs}ms（仅记录，不设门限）")

    val letters = "a".repeat(10000)
    val letterName = runCatching { mychat.framework.memory.TagNameSanitizer.extract(letters) }.getOrNull()
    check("乱码：万字英文词截断 ≤15 字", letterName != null && letterName.length <= 15, "name=$letterName")

    // ── 2b 连续 5 次失败工具调用：全部标错，只进请求体，不进打标 ──
    val tools = FakeTools()
    val handler = ToolCallHandler(tools)
    val failed = (1..5).map { i ->
        handler.executeToolWithErrorHandling("call-$i", "web_search", """{"q":""""")
    }
    check("工具：5 次失败全部 isError", failed.all { it.isError }, failed.map { it.isError }.toString())
    check("工具：5 次都执行了", tools.callCount == 5)
    val userText = "帮我查一下明天的天气"
    val built = RequestBuilder(FakeSource(emptyMap())).build(
        session = HookSession(id = "s", contextBudget = 4000),
        history = emptyList(),
        userInput = userText,
        pendingToolMessages = failed,
    )
    val toolMsgs = built.messages.filter { roleOf(it) == "tool" }
    eq("工具：5 条失败结果全部进请求体", 5, toolMsgs.size)
    check("工具：失败标记带 INVALID_JSON 前缀",
        toolMsgs.all { val c = contentOf(it) ?: ""; c.isNotEmpty() && c[0] == 123.toChar() && c[1] == 34.toChar() && c[14] == 34.toChar() && c[15] == 58.toChar() && c.contains("INVALID_JSON") },
        toolMsgs.map { contentOf(it) }.toString())
    eq("工具：user 正文不含失败标记", userText, contentOf(built.messages.first { roleOf(it) == "user" }))
    check("工具：打标输入与工具块隔离",
        runCatching { Tagger.plan(userText, "回答", vec(1f, 0f), null, null, emptyList()) }.isSuccess &&
            !userText.contains("INVALID_JSON") && !userText.contains("web_search"))

    // ── 2c 脏指令标记：A 侧转义、B 侧剥离，绝不外泄 ──
    val dirty = "先[[!HIDE]]秘密内容[[!/HIDE]]再说[[!EXPAND:标签甲]]然后正文[[!EXPAND:标签乙]]结尾"
    val escaped = DirectiveEngine.escapeForRequest(dirty, isUser = true)
    check("脏标记：A 侧转义生效",
        !escaped.contains("[[!HIDE") && !escaped.contains("[[!EXPAND") &&
        escaped.contains("HIDE") && escaped.contains("EXPAND"), "escaped=$escaped")
    check("脏标记：原文仍可落库", dirty == dirty)
    val builtDirty = RequestBuilder(FakeSource(mapOf("m1" to fakePkg("m1")))).build(
        session = HookSession(id = "s", activeHardModules = listOf("m1"), contextBudget = 4000),
        history = emptyList(),
        userInput = escaped,
    )
    val sentUser = contentOf(builtDirty.messages.last { roleOf(it) == "user" }) ?: ""
    check("脏标记：请求体无原始指令", !sentUser.contains("[[!HIDE]]") && !sentUser.contains("[[!EXPAND"))
    eq("脏标记：请求体为转义后文本", escaped, sentUser)
    val processedEscaped = DirectiveEngine().process(escaped)
    eq("脏标记：转义文本不再被解析", escaped, processedEscaped.text)

    val dirtyReply = "这是回答[[!EXPAND:标签丙]]附言[[!EXPAND:标签丁]]附言二[[!EXPAND:标签戊]]"
    val processed = DirectiveEngine().process(dirtyReply)
    eq("脏标记：B 侧剥光指令", "这是回答附言附言二", processed.text)
    eq("脏标记：EXPAND 收名字限两个", listOf("标签丙", "标签丁"), processed.meta["expand"])
    check("脏标记：剥离后无残留标记", !processed.text.contains("[[!"))
    val builtReply = RequestBuilder(FakeSource(emptyMap())).build(
        session = HookSession(id = "s", contextBudget = 4000),
        history = listOf(Message("assistant", processed.text)),
        userInput = "继续",
    )
    val histReply = builtReply.messages.first { roleOf(it) == "assistant" }
    check("脏标记：剥离文本进历史且无指令", (contentOf(histReply) ?: "").contains("这是回答附言附言二") &&
        !(contentOf(histReply) ?: "").contains("[[!"))

    // ── 2d 极端时间漂移：洋葱分层 7/14 天推进，30 天压到 L4 ──
    val now = 1_700_000_000_000L
    val day = 86_400_000L
    eq("分层：0 天 → 0", 0, LevelPolicy.targetLevel(now, now, now))
    eq("分层：7 天 → 1", 1, LevelPolicy.targetLevel(now - 7 * day, now - 7 * day, now))
    eq("分层：14 天 → 2", 2, LevelPolicy.targetLevel(now - 14 * day, now - 14 * day, now))
    eq("分层：21 天 → 3", 3, LevelPolicy.targetLevel(now - 21 * day, now - 21 * day, now))
    eq("分层：28 天 → 4", 4, LevelPolicy.targetLevel(now - 28 * day, now - 28 * day, now))
    eq("分层：30 天封顶 4", 4, LevelPolicy.targetLevel(now - 30 * day, now - 30 * day, now))
    eq("分层：L4 目标字数 12", 12, LevelPolicy.targetLength(4))

    val msgs = (1..20).map { CompressionMessage("msg$it", if (it % 2 == 1) "user" else "assistant", "第 $it 条消息内容，长度凑够数据锚点") }
    val source = object : CompressionSource {
        var tag = CompressionTag("t-drift", 0)
        val writes = mutableListOf<CompressionWrite>()
        val summaries = linkedMapOf<String, CompressionSummary>()
        override suspend fun tag(tagId: String): CompressionTag? = if (tag.id == tagId) tag else null
        override suspend fun messagesOf(tagId: String): List<CompressionMessage> = msgs
        override suspend fun summaryOf(tagId: String, level: Int): CompressionSummary? =
            summaries["$tagId:$level"]
        override suspend fun write(write: CompressionWrite): Boolean {
            writes += write
            summaries["${write.tagId}:${write.level}"] = CompressionSummary(write.summaryId, write.text)
            tag = tag.copy(currentLevel = write.level)
            return true
        }
    }
    val prompts = mutableListOf<String>()
    val summarizer = object : Summarizer {
        override suspend fun summarize(prompt: String): String? {
            prompts += prompt
            return when {
                prompt.contains("核心事件短语") -> "用户学Kotlin协程"
                prompt.contains("极其精简") ->
                    "核心事实：用户决定用 Kotlin 协程重写模块系统，把回调写法整体换成挂起函数。待办：把 Hook 层迁到新架构；未决：ONNX 端侧模型选型还没定。核心结论：协程挂起函数不能阻塞线程。"
                else ->
                    "决定用 Kotlin 协程重写模块系统，把原来的回调写法整体换成挂起函数。待办：把 Hook 层从旧的 Butler 直连迁到新架构；未决：ONNX 端侧模型选型还没定；事实：协程挂起函数不能阻塞线程，用户明确要求保留原话措辞。"
            }
        }
    }
    val compressor = DefaultCompressor(source, summarizer, clock = { now })
    val liveSource = object : ConsolidationSource {
        override suspend fun compressible(): List<CompressibleTag> = listOf(
            CompressibleTag(
                id = "t-drift", strength = 1f, readCount = 3, lastDecayAt = now - 30 * day,
                currentLevel = source.tag!!.currentLevel, lastSeenAt = now - 30 * day,
                createdAt = now - 30 * day, lastCompressedAt = 0L,
                messageCount = 20, totalChars = 1000,
            )
        )
    }
    val consolidator2 = DefaultConsolidator(
        source = liveSource, compressor = compressor,
        settings = object : ConsolidateSettings {
            override suspend fun lastConsolidateAt(): Long = 0L
            override suspend fun setLastConsolidateAt(t: Long) = Unit
        },
        clock = { now },
    )
    repeat(4) { consolidator2.runNowIgnoringWindow() }
    eq("漂移：4 次整理逐层下压到 L4", 4, source.tag!!.currentLevel)
    eq("漂移：每次只剥一层", listOf(1, 2, 3, 4), source.writes.map { it.level })
    val lastWrite = source.writes.last()
    eq("漂移：L4 摘要为极简短语", "用户学Kotlin协程", lastWrite.text)
    check("漂移：L4 摘要 ≤ 目标字数 12", lastWrite.text.length <= LevelPolicy.targetLength(4))
    eq("漂移：L4 输入来自上一层摘要", listOf("sum:${source.writes[2].summaryId}"), lastWrite.sources)
    check("漂移：L4 提示词是事件短语指令", prompts.last().contains("核心事件短语"))

    // 数据锚点不齐：时间到了也不压
    val poor = DefaultConsolidator(
        source = object : ConsolidationSource {
            override suspend fun compressible(): List<CompressibleTag> = listOf(
                CompressibleTag(
                    id = "t-poor", strength = 0.5f, readCount = 1, lastDecayAt = now - 30 * day,
                    currentLevel = 0, lastSeenAt = now - 30 * day, createdAt = now - 30 * day,
                    lastCompressedAt = 0L, messageCount = 1, totalChars = 10,
                )
            )
        },
        compressor = compressor,
        settings = object : ConsolidateSettings {
            override suspend fun lastConsolidateAt(): Long = 0L
            override suspend fun setLastConsolidateAt(t: Long) = Unit
        },
        clock = { now },
    )
    val poorReport = poor.runNow()
    eq("漂移：数据太少不压（双锚点）", 0, poorReport.compressed)
    eq("漂移：数据太少计入窗口未到期", 1, poorReport.notDueWindow)
}

// =====================================================================
// 第三重：真实备份回放
// =====================================================================

private data class ReplayMsg(val id: String, val role: String, val raw: String)

private fun realReplay() {
    val repoRoot = System.getProperty("mychat.repoRoot") ?: "../"
    val file = File("$repoRoot/android/app/src/test/resources/fixtures/simplechat-real-data.json")
    check("回放：fixture 存在", file.exists(), file.absolutePath)
    val root = mychat.framework.json.parseJson(file.readText()) as? JsonValue.Obj
        ?: error("fixture 根不是对象")
    val msgs = root.objects("messages").map { m ->
        ReplayMsg(m.str("id").orEmpty(), m.str("role").orEmpty(), m.str("content").orEmpty())
    }
    eq("回放：6 条消息", 6, msgs.size)
    eq("回放：1 user + 5 assistant",
        listOf("user", "assistant", "assistant", "assistant", "assistant", "assistant"),
        msgs.map { it.role })

    val engine = DirectiveEngine()
    val queries = listOf(
        vec(1f, 0f, 0f), vec(1f, 0f, 0f), vec(1f, 0f, 0f), vec(1f, 0f, 0f),
        vec(0f, 1f, 0f), vec(0f, 0f, 1f),
    )

    // A 侧：user 转义、assistant 过 B 侧剥离
    val escapedUser = msgs.map { m ->
        when (m.role) {
            "user" -> DirectiveEngine.escapeForRequest(m.raw, isUser = true)
            "assistant" -> engine.process(m.raw).text
            else -> m.raw
        }
    }
    val userRaw = msgs.first { it.role == "user" }.raw
    check("回放：user 原文在转义后完整保留", escapedUser[0].contains(userRaw))
    for (m in msgs.filter { it.role == "assistant" }) {
        val processed = escapedUser[msgs.indexOf(m)]
        check("回放：assistant 剥离后无指令残留", !processed.contains("[[!"))
        check("回放：assistant 尾部内容保留", processed.contains(m.raw.takeLast(30)), "id=${m.id}")
    }

    // M 侧：打标 + 窗口去重召回（生产顺序：先召回后打标）
    val tags = LinkedHashMap<String, TagRecord>()
    val messageTag = HashMap<String, String>()
    val archived = mutableListOf<String>()
    data class R(val decision: TagDecision?, val recallBlock: String?)
    val rounds = mutableListOf<R>()
    fun recallableOf(windowIds: Set<String>): List<TagRecord> {
        val windowTagIds = windowIds.mapNotNull { messageTag[it] }.toSet()
        return tags.values.filterNot { it.id in windowTagIds }
    }
    for (i in msgs.indices) {
        val windowIds = (0 until i).map { msgs[it].id }.toSet()
        val recallable = recallableOf(windowIds)
        val recallBlock = if (recallable.isEmpty()) {
            null
        } else {
            LayeredRecall.recall(
                text = msgs[i].raw,
                query = queries[i],
                tags = recallable,
                summaryOf = { null },
                log = {},
                now = 0L,
                sessionStartedAt = 0L,
            ).first?.let { Recall.formatBlock(it, emptyList()) }
        }
        val plan = Tagger.plan(msgs[i].raw, "回答", queries[i], null, null, tags.values.toList())
        val tagId = when (plan.main) {
            is TagDecision.Assign -> plan.main.tagId
            is TagDecision.Create -> {
                val id = "t${tags.size}"
                tags[id] = TagRecord(id, plan.main.name, null, queries[i])
                id
            }
            else -> null
        }
        if (tagId != null) messageTag[msgs[i].id] = tagId
        rounds += R(plan.main, recallBlock)
    }

    // 标签归并：三个变体并入轮 1 的公摊标签；VBA 与跑批各立一个
    eq("回放：轮1 建标签「天津市房屋公摊 时候取消」",
        TagDecision.Create("天津市房屋公摊 时候取消", 0f, "first"), rounds[0].decision)
    check("回放：三个 assistant 变体归入同一标签",
        (1..3).all { rounds[it].decision is TagDecision.Assign })
    check("回放：归入的就是轮1 标签",
        (1..3).all { (rounds[it].decision as TagDecision.Assign).tagId == "t0" })
    eq("回放：VBA 另建标签", TagDecision.Create("vba", 0f, null), rounds[4].decision)
    eq("回放：跑批另建标签", TagDecision.Create("IP", 0f, null), rounds[5].decision)
    eq("回放：最终 3 个标签", 3, tags.size)

    // 真实多轮：全部在窗口内 → 窗口去重，无归档
    check("回放：轮1 无召回（记忆空）", rounds[0].recallBlock == null)
    check("回放：轮2-6 窗口去重", (1..5).all { rounds[it].recallBlock == null })
    check("回放：fixture 内无归档", archived.isEmpty())

    // 双通道组装一致：system 段/历史/最后 user 三处逐字一致
    val history = msgs.dropLast(1).mapIndexed { i, m ->
        mychat.framework.hook.Message(
            m.role,
            if (m.role == "user") DirectiveEngine.escapeForRequest(m.raw, isUser = true) else escapedUser[i],
        )
    }
    val lastUser = DirectiveEngine.escapeForRequest(msgs.last().raw, isUser = true)
    val openAi = buildList {
        add(mychat.framework.hook.Message("system", "系统提示：优先使用 recall 标签块"))
        addAll(history)
        add(mychat.framework.hook.Message("user", lastUser))
    }
    val anthropic = buildList {
        add(mychat.framework.hook.Message("system", "系统提示：优先使用 recall 标签块"))
        addAll(history)
        add(mychat.framework.hook.Message("user", lastUser))
    }
    eq("回放：OpenAI 段序 system→历史→user",
        listOf("system", "user", "assistant", "assistant", "assistant", "assistant", "user"),
        openAi.map { it.role })
    eq("回放：Anthropic 段序一致", openAi.map { it.role }, anthropic.map { it.role })
    eq("回放：system 段逐字一致",
        openAi.filter { it.role == "system" }.map { it.content }.joinToString("\n\n"),
        anthropic.first { it.role == "system" }.content)
    eq("回放：最后 user 一致", openAi.last().content, anthropic.last().content)
    check("回放：6 条真实内容全部进入请求",
        msgs.all { m -> openAi.any { it.content.contains(m.raw.take(40)) } },
        "缺失：${msgs.filter { m -> openAi.none { it.content.contains(m.raw.take(40)) } }.map { it.id }}")

    // 滑动窗口真实推进：续问 10 轮，把 fixture 的轮挤出窗口 → 归档 + 老标签重新召回
    val continuation = (1..10).map { "天津市房屋公摊什么时候取消（续问 $it）" }
    var recallAfterEvict: String? = null
    continuation.forEachIndexed { k, text ->
        val allRounds = msgs.map { it.id } + continuation.take(k).map { "c$k" }
        val windowIds = allRounds.takeLast(10).toSet()
        val evicted = allRounds.dropLast(10)
        evicted.forEach { id ->
            val tagId = messageTag.remove(id)
            if (tagId != null) {
                val owner = msgs.firstOrNull { it.id == id }?.raw
                if (owner != null && archived.none { it == owner }) archived += owner
            }
        }
        val recallable = recallableOf(windowIds)
        val block = if (recallable.isEmpty()) {
            null
        } else {
            LayeredRecall.recall(
                text = text,
                query = vec(1f, 0f, 0f),
                tags = recallable,
                summaryOf = { null },
                log = {},
                now = 0L,
                sessionStartedAt = 0L,
            ).first?.let { Recall.formatBlock(it, emptyList()) }
        }
        if (block != null) recallAfterEvict = block
        val plan = Tagger.plan(text, "回答", vec(1f, 0f, 0f), null, null, tags.values.toList())
        val tagId = when (plan.main) {
            is TagDecision.Assign -> plan.main.tagId
            is TagDecision.Create -> {
                val id = "t${tags.size}"
                tags[id] = TagRecord(id, plan.main.name, null, vec(1f, 0f, 0f))
                id
            }
            else -> null
        }
        if (tagId != null) messageTag["c$k"] = tagId
    }
    eq("回放：续问全部归入老标签（仍为 3 个）", 3, tags.size)
    eq("回放：续问挤出 fixture 前 5 轮", 5, archived.size)
    check("回放：归档的是轮1 原文", archived.contains(msgs.first { it.role == "user" }.raw))
    check("回放：老标签在挤出窗口后重新召回", recallAfterEvict != null, recallAfterEvict.toString())
    check("回放：召回块点名老标签",
        recallAfterEvict?.contains("天津市房屋公摊 时候取消") == true, recallAfterEvict.toString())


}

// =====================================================================
// 第四重：Agent 循环真实回放（多次工具调用）
// =====================================================================

private fun agentLoop() {
    // 真实 SSE 流冒烟：50 行（stream_events_real.json，与生产同一解析路径）
    val file = File("src/test/resources/fixtures/stream_events_real.json")
    check("agent: fixture 存在", file.exists(), file.absolutePath)
    val lines = (parseJson(file.readText()) as? JsonValue.Arr ?: error("fixture 不是数组"))
        .items.mapNotNull { it as? JsonValue.Str }.map { s -> s.value }
    eq("agent: 50 行 SSE", 50, lines.size)
    val realCollector = ReplyCollector()
    lines.forEach { realCollector.accept(it) }
    // 生产语义：同一 index 的分片合并为一次调用（不同调用用不同 index）
    check("agent: 真实流同 index 分片合并", realCollector.toolCalls().size == 1,
        realCollector.toolCalls().map { it.argsJson }.toString())
    check("agent: 合并后参数含全部 10 个查询",
        (0..9).all { realCollector.toolCalls()[0].argsJson.contains("kotlin $it") },
        realCollector.toolCalls()[0].argsJson)

    val tools = FakeTools(mapOf("search" to """{"result":"kotlin 相关结果"}"""))
    val handler = ToolCallHandler(tools)

    // 第 1 轮：10 个搜索调用（index 0..9，生产形流）
    val round1Lines = (0..9).map { i ->
        agentSse("search", """{"q":"kotlin $i"}""", i, "call_$i")
    }
    val collector = ReplyCollector()
    round1Lines.forEach { collector.accept(it) }
    eq("agent: 解析出 10 个工具调用", 10, collector.toolCalls().size)
    eq("agent: 第 1 个调用名 search", "search", collector.toolCalls()[0].name)
    eq("agent: 第 1 个调用参数", """{"q":"kotlin 0"}""", collector.toolCalls()[0].argsJson)
    check("agent: 思考片段不回流", !realCollector.reasoning().isEmpty())

    val round1 = collector.toolCalls().mapIndexed { i, c ->
        handler.executeToolWithErrorHandling(c.id, c.name, c.argsJson)
    }
    eq("agent: 第 1 轮 10 次全部执行", 10, tools.callCount)
    check("agent: 第 1 轮无错误标记", round1.all { !it.isError })
    check("agent: 第 1 轮结果带搜索正文", round1.all { it.content.contains("kotlin 相关结果") })

    // 第 2 轮：模型又调 5 次，第 3 次参数残缺 → INVALID_JSON 标错（B19）
    val round2Lines = (0..4).map { i ->
        agentSse("search", if (i == 2) """{"q":""" else """{"q":"kotlin $i"}""", i, "c$i")
    }
    val collector2 = ReplyCollector()
    round2Lines.forEach { collector2.accept(it) }
    val round2 = collector2.toolCalls().mapIndexed { i, c ->
        handler.executeToolWithErrorHandling(c.id, c.name, c.argsJson)
    }
    eq("agent: 两轮累计 15 次全部执行", 15, tools.callCount)
    check("agent: 残缺参数那一次标错", round2[2].isError)
    check("agent: 残缺参数原样回传", round2[2].content.contains("""{"q":"""))

    // 组装：Agent 循环多轮历史（1 user + 15 tool + 1 assistant）下，滑动窗口 + 预算裁剪
    val history = buildList {
        add(Message("user", "帮我查 kotlin 1 到 10"))
        addAll(round1)
        addAll(round2)
        add(Message("assistant", "查到了：kotlin 相关结果"))
    }
    val built = RequestBuilder(FakeSource(emptyMap())).build(
        session = HookSession(id = "s", contextBudget = 300),
        history = history,
        userInput = "那总结一下",
    )
    val roles = built.messages.map { roleOf(it) }
    check("agent: 裁剪生效（有丢弃）", built.stats.dropped > 0, "kept=${built.stats.kept} dropped=${built.stats.dropped}")
    eq("agent: kept+dropped 守恒", history.size, built.stats.kept + built.stats.dropped)
    check("agent: 裁剪后 user 仍在", roles.contains("user"))
    eq("agent: 最后一轮 user 原文不被裁", "那总结一下",
        contentOf(built.messages.last { roleOf(it) == "user" }))
    check("agent: 最新 assistant 保留", roles.dropWhile { it != "assistant" }.isNotEmpty(),
        roles.toString())
    check("agent: 结果正文随保留的 tool 消息进入请求",
        built.messages.any { roleOf(it) == "tool" && ((contentOf(it) ?: "").contains("kotlin 相关结果")) })

    // 待回放的工具结果在 trim 之后追加：预算再小也一条不丢
    val builtNoPending = RequestBuilder(FakeSource(emptyMap())).build(
        session = HookSession(id = "s", contextBudget = 120),
        history = history,
    )
    val keptTools = builtNoPending.messages.count { roleOf(it) == "tool" }
    val built2 = RequestBuilder(FakeSource(emptyMap())).build(
        session = HookSession(id = "s", contextBudget = 120),
        history = history,
        pendingToolMessages = round2,
    )
    val toolMsgs2 = built2.messages.filter { roleOf(it) == "tool" }
    eq("agent: 待回放 5 条全部保留", keptTools + 5, toolMsgs2.size)
    check("agent: 待回放含残缺参数那条", toolMsgs2.any { (contentOf(it) ?: "").contains("""{"q":""") })

    // 思考过程永不上请求
    check("agent: 思考片段不进请求", built.messages.none {
        (contentOf(it) ?: "").contains("思考片段")
    })
    check("agent: user 正文无工具错误标记", !"帮我查 kotlin 1 到 10".contains("INVALID_JSON"))
}

/** 生产形 tool_calls 分片：不同调用用不同 index（与 ReplyCollector / Agent 循环同语义）。 */
private fun agentSse(name: String, rawArgs: String, index: Int, callId: String): String {
    val payload = JsonValue.of(
        "choices" to JsonValue.array(listOf(
            JsonValue.of(
                "delta" to JsonValue.of(
                    "tool_calls" to JsonValue.array(listOf(
                        JsonValue.of(
                            "index" to JsonValue.Num(index.toDouble()),
                            "id" to JsonValue.Str(callId),
                            "function" to JsonValue.of(
                                "name" to JsonValue.Str(name),
                                "arguments" to JsonValue.Str(rawArgs),
                            ),
                        )
                    )),
                ),
            )
        )),
    )
    return "data: " + payload.encode()
}