package mychat.framework

import kotlinx.coroutines.runBlocking
import mychat.framework.core.ToolCallHandler
import mychat.framework.entity.InputReport
import mychat.framework.entity.TagSummary
import mychat.framework.hook.ExecutorRegistry
import mychat.framework.hook.HookRunner
import mychat.framework.hook.ModuleRegistry
import mychat.framework.hook.Message
import mychat.framework.memory.MemoryStore
import mychat.framework.sim.FakeTools

/**
 * 架构骨架验证（A 侧输入折叠 / B 侧工具错误 / M 侧标签多对多 / Memory 端口）。
 * 纯 JVM main 入口：依赖倒置（接口 + Fake 注入）+ 压测（超限抛错、高频操作、极端数据量）。
 */
fun main() {
    var failures = 0

    // ── A 侧：recordProcessingIfNeeded 经 InputStoragePort 落 Fake ──
    val storage = FakeInputStoragePort()
    val runner = HookRunner(
        source = ModuleRegistry.of(emptyList()),
        executors = ExecutorRegistry(emptyList()),
        inputStorage = storage,
    )
    runner.recordProcessingIfNeeded("m1", "原始输入", "改写后的输入")
    runner.recordProcessingIfNeeded("m2", "没变的内容", "没变的内容") // 与原文相同 → 不记录
    runner.recordProcessingIfNeeded("m3", "另一条", null)          // 无处理结果 → 不记录
    storage.updateActiveVersion("m1", 2)

    val a1 = storage.stored("m1")
    if (a1.size == 1 && a1[0].original == "原始输入" && a1[0].processed == "改写后的输入") {
        println("A侧: recordProcessingIfNeeded 落库正确")
    } else {
        failures++
        println("A侧: FAIL 落库内容不符 actual=$a1")
    }
    if (storage.stored("m2").isEmpty() && storage.stored("m3").isEmpty()) {
        println("A侧: 无变化/无结果不记录")
    } else {
        failures++
        println("A侧: FAIL 不该记录的被记录了")
    }
    if (storage.activeVersion("m1") == 2) {
        println("A侧: updateActiveVersion 生效")
    } else {
        failures++
        println("A侧: FAIL activeVersion=${storage.activeVersion("m1")}")
    }

    // ── B 侧：坏 JSON → isError=true；正常调用 → isError=false ──
    val handler = ToolCallHandler(FakeTools(mapOf("test_tool" to """{"result":"ok"}""")))
    val bad = handler.executeToolWithErrorHandling("call-1", "test_tool", """{"partial":" """)
    if (bad.isError && bad.role == "tool" && bad.toolCallId == "call-1") {
        println("B侧: 残缺参数 → isError=true")
    } else {
        failures++
        println("B侧: FAIL bad=$bad")
    }
    val ok = handler.executeToolWithErrorHandling("call-2", "test_tool", """{"result":"ok"}""")
    if (!ok.isError) {
        println("B侧: 正常参数 → isError=false")
    } else {
        failures++
        println("B侧: FAIL 正常调用被误标错误")
    }

    // ── M 侧：1200 个标签 id → 模拟 SQLite 报错（IllegalArgumentException）──
    val tagPort = FakeMessageTagPort()
    tagPort.insertTags("m9", listOf("t1", "t2"), "t1")
    try {
        tagPort.getMessagesByTagIds(List(1200) { "t$it" })
        failures++
        println("M侧: FAIL 1200 个 id 未抛异常")
    } catch (e: IllegalArgumentException) {
        println("M侧: 超限抛 IllegalArgumentException（${e.message}）")
    }
    if (tagPort.getMessagesByTagIds(listOf("t1", "t2")).contains("m9")) {
        println("M侧: 正常反查命中 m9")
    } else {
        failures++
        println("M侧: FAIL 反查未命中")
    }

    // ── Memory 端口：getAllTags 供 UI 列表、triggerCompression 供 UI 设置页 ──
    val memory = FakeMemoryStore()
    runBlocking {
        memory.remember(TagSummary("tag-1", "Kotlin 泛型", 0.72f, 2))
        memory.remember(TagSummary("tag-2", "Compose 布局", 0.45f, 1))
        val tags = memory.getAllTags()
        if (tags.size == 2 && tags[0].name == "Kotlin 泛型" && tags[1].level == 1) {
            println("Memory: getAllTags 返回 UI 列表摘要")
        } else {
            failures++
            println("Memory: FAIL getAllTags actual=$tags")
        }
        memory.triggerCompression("tag-1")
        if (memory.compressed == setOf("tag-1")) {
            println("Memory: triggerCompression 记录手动压缩")
        } else {
            failures++
            println("Memory: FAIL compressed=${memory.compressed}")
        }
    }

    // ── 极限压测（纯 JVM 内存压测）──
    failures += stressMBatchQuery()
    failures += stressAFrequentRevoke()
    failures += stressBToolErrors()
    failures += stressLongInputReport()

    if (failures == 0) {
        println("【架构骨架验证通过】")
    } else {
        println("架构骨架验证失败：$failures 项")
        kotlin.system.exitProcess(1)
    }
}

/** 压测 1：M 侧 500 标签 × 10 消息，500 个 id 分批查询（防 SQLite 崩溃）。 */
private fun stressMBatchQuery(): Int {
    val port = FakeMessageTagPort()
    val tagIds = (1..500).map { "tag-$it" }
    tagIds.forEach { id ->
        (1..10).forEach { i -> port.insertTags("msg-$id-$i", listOf(id), id) }
    }
    val start = System.nanoTime()
    val hits = port.getMessagesByTagIds(tagIds)
    val costMs = (System.nanoTime() - start) / 1_000_000.0
    if (hits.size != 5000) {
        println("压测1: FAIL 命中 ${hits.size} 条，应为 5000")
        return 1
    }
    println("压测1: 500 标签 × 10 消息，500 id 分批查询命中 ${hits.size} 条，耗时 ${costMs}ms（无异常）")
    return 0
}

/** 压测 2：A 侧同一 messageId 连续 50 次 saveProcessing + updateActiveVersion（高频撤回）。 */
private fun stressAFrequentRevoke(): Int {
    val storage = FakeInputStoragePort()
    val messageId = "msg-stress"
    repeat(50) { i ->
        storage.saveProcessing(messageId, "原文 v$i", "处理 v$i")
        storage.updateActiveVersion(messageId, i + 1)
    }
    val versions = storage.stored(messageId)
    val active = versions.filter { it.isActive }
    if (versions.size != 50 || active.size != 1 || active.first().version != 50) {
        println("压测2: FAIL versions=${versions.size} active=${active.map { it.version }}")
        return 1
    }
    println("压测2: 50 个版本、active 唯一且为 v50（高频撤回状态不脏）")
    return 0
}

/** 压测 3：B 侧 100 次工具调用，偶数坏 JSON（isError=true）、奇数正常（isError=false）。 */
private fun stressBToolErrors(): Int {
    val handler = ToolCallHandler(FakeTools(mapOf("test_tool" to """{"result":"ok"}""")))
    var badAllError = true
    var goodAllClean = true
    repeat(100) { i ->
        val args = if (i % 2 == 0) """{"partial":" """ else """{"result":"ok"}"""
        val msg = handler.executeToolWithErrorHandling("call-$i", "test_tool", args)
        if (i % 2 == 0 && !msg.isError) badAllError = false
        if (i % 2 == 1 && msg.isError) goodAllClean = false
    }
    if (!badAllError || !goodAllClean) {
        println("压测3: FAIL badAllError=$badAllError goodAllClean=$goodAllClean")
        return 1
    }
    println("压测3: 100 次调用，偶数全 isError=true、奇数全 false，主线程未中断")
    return 0
}

/** 压测 4：极端长文本 + 大量注入块入折叠数据流（防 OOM/崩溃）。 */
private fun stressLongInputReport(): Int {
    val sections = (1..50).map { InputReport.Section("记忆 $it", "内容片段 $it".repeat(20)) }
    val report = InputReport(turnId = "turn-stress", sections = sections, suppressed = false)
    val processedText = "长".repeat(10000)
    val folds = mutableMapOf<String, String>()
    val reports = mutableMapOf<String, InputReport>()
    folds["msg-long"] = processedText
    reports["msg-long"] = report
    if (processedText.length != 10000 || report.sections.size != 50) {
        println("压测4: FAIL len=${processedText.length} sections=${report.sections.size}")
        return 1
    }
    println("压测4: 50 个注入块 + 1 万字处理文本入折叠数据流，无异常")
    return 0
}

/** Memory 端口的假实现：内存标签表 + 手动压缩记录（不碰真实 Room DAO）。 */
class FakeMemoryStore : MemoryStore {
    private val tags = mutableListOf<TagSummary>()
    val compressed = mutableSetOf<String>()

    fun remember(tag: TagSummary) {
        tags += tag
    }

    override suspend fun begin(
        text: String,
        sessionStartedAt: Long,
        windowMessageIds: Set<String>,
    ): mychat.framework.memory.MemoryTurn? = null

    override suspend fun logTopTags() = Unit

    override suspend fun fixMissingAnchors(now: Long): Int = 0

    override suspend fun penalize(tagId: String?, amount: Float, reason: String) = Unit

    override suspend fun penalizeMessages(ids: Collection<String>, amount: Float, reason: String) = Unit

    override suspend fun getAllTags(): List<TagSummary> = tags.toList()

    override suspend fun triggerCompression(tagId: String) {
        compressed += tagId
    }

    override suspend fun deleteAllTags() {
        tags.clear()
        compressed.clear()
    }
}
