package mychat.framework

import mychat.framework.core.ChatEngine
import mychat.framework.core.ChatTransport
import mychat.framework.core.RequestBuilder
import mychat.framework.core.StreamOutcome
import mychat.framework.core.ToolRunner
import mychat.framework.core.TurnResult
import mychat.framework.hook.AuditLog
import mychat.framework.hook.Caps
import mychat.framework.hook.GatedHostBridge
import mychat.framework.entity.OutputReport
import mychat.framework.hook.HookAResult
import mychat.framework.hook.HookBResult
import mychat.framework.hook.HookRunner
import mychat.framework.hook.HookSession
import mychat.framework.hook.HostBridge
import mychat.framework.hook.JsExecutor
import mychat.framework.hook.Message
import mychat.framework.hook.ModuleDispatcher
import mychat.framework.hook.ModuleManifest
import mychat.framework.hook.ModulePackage
import mychat.framework.hook.ModuleRegistry
import mychat.framework.hook.UsageInference
import mychat.framework.entity.Notice
import mychat.framework.entity.NoticePriority
import mychat.framework.json.parseJson
import mychat.framework.session.CircuitBreakerState
import kotlin.system.exitProcess

private var passed = 0
private val failures = mutableListOf<String>()

private fun check(name: String, cond: Boolean, detail: String? = null) {
    if (cond) {
        passed++
    } else {
        failures += name
        println("FAIL  $name" + (detail?.let { "  ($detail)" } ?: ""))
    }
}

private fun eq(name: String, expected: Any?, actual: Any?) =
    check(name, expected == actual, "expected=$expected actual=$actual")

fun main() {
    emptyEnabledTests()
    localShortCircuitTests()
    traceAccumulationTests()
    sessionCapabilityTests()
    usageInferenceTests()
    prefixTests()
    toolTurnSkipsHookBTests()
    hookSessionNewFieldTests()
    outputReportTests()
    circuitBreakerStateTests()
    noticePriorityTests()

    println()
    println("PASS $passed / ${passed + failures.size}")
    if (failures.isNotEmpty()) {
        failures.forEach { println("  - $it") }
        exitProcess(1)
    }
}

private fun pkg(
    id: String,
    hooks: List<String>,
    caps: Map<String, Int> = emptyMap(),
    prefix: String? = null
): ModulePackage =
    ModulePackage(
        manifest = ModuleManifest(
            id = id,
            name = id,
            hooks = hooks,
            capabilities = caps,
            prefix = prefix
        ),
        body = "",
        scripts = mapOf("main.js" to "x"),
        references = emptyMap()
    )

/** 数调用次数：用来证明"没有走执行器"。 */
private class CountingExecutor(
    private val reply: (String, String, HostBridge) -> String?
) : JsExecutor {
    var calls = 0

    override fun execute(scriptRef: String, inputJson: String, host: HostBridge): String? {
        calls++
        return reply(scriptRef, inputJson, host)
    }
}

private fun emptyEnabledTests() {
    val source = ModuleRegistry.of(listOf(pkg("calc", listOf("input"))))
    val executor = CountingExecutor { _, _, _ -> """{"type":"local","text":"不该被调用"}""" }
    val runner = HookRunner(source, executor)
    val session = HookSession(id = "s")   // activeHardModules 为空

    val result = runner.input(session, "原始输入")
    check("runner: 未启用模块时放行", result is HookAResult.Pass)
    eq("runner: 未启用模块时保留原文", "原始输入", result.text)
    eq("runner: 未启用模块时不碰执行器", 0, executor.calls)
    eq("runner: 未启用模块时没有轨迹", 0, runner.lastTrace().size)

    val out = runner.output(session, "模型输出")
    check("runner: 钩子 B 未启用时放行", out is HookBResult.Pass)
    eq("runner: 钩子 B 未启用时保留原文", "模型输出", out.text)
    eq("runner: 钩子 B 未启用时仍不碰执行器", 0, executor.calls)
    eq("runner: 钩子 B 未启用时不建 dispatcher（无轨迹）", 0, runner.lastTrace().size)

    runner.clearTrace()
    eq("runner: clearTrace 清空", 0, runner.lastTrace().size)
}

private fun localShortCircuitTests() {
    val source = ModuleRegistry.of(listOf(pkg("calc", listOf("input"))))
    val executor = CountingExecutor { _, _, _ -> """{"type":"local","text":"12*37 = 444"}""" }
    val runner = HookRunner(source, executor)
    val session = HookSession(id = "s", activeHardModules = listOf("calc"))

    val result = runner.input(session, "算一下 12*37", history = listOf(Message("user", "上一句")))
    check("runner: 本地短路返回 local", result is HookAResult.Local, "实际 ${result::class.simpleName}")
    eq("runner: 本地短路文本", "12*37 = 444", result.text)
    // 只执行一次：既没有重跑，也没有走到第二次模块
    eq("runner: 本地短路只执行一次模块", 1, executor.calls)
    check("runner: 本地短路有 hookA 轨迹", runner.lastTrace().any { it.tag == "hookA" })
}

private fun traceAccumulationTests() {
    val source = ModuleRegistry.of(listOf(pkg("calc", listOf("input"))))
    val executor = CountingExecutor { _, _, _ -> """{"type":"pass","text":""}""" }
    val runner = HookRunner(source, executor)
    val session = HookSession(id = "s", activeHardModules = listOf("calc"))

    runner.input(session, "第一轮")
    val afterFirst = runner.lastTrace().size
    runner.input(session, "第二轮")
    val afterSecond = runner.lastTrace().size

    check("runner: 每轮都留下轨迹", afterFirst > 0, "afterFirst=$afterFirst")
    check("runner: 轨迹跨轮累积", afterSecond > afterFirst, "$afterFirst -> $afterSecond")
    eq("runner: 两轮各执行一次", 2, executor.calls)
}

private fun sessionCapabilityTests() {
    // 模块声明了 data.session，返回它看到的 session.id
    val source = ModuleRegistry.of(
        listOf(pkg("probe", listOf("input"), mapOf(Caps.DATA_SESSION to 3)))
    )
    val executor = CountingExecutor { _, _, host ->
        val raw = host.requestLocalAction(Caps.DATA_SESSION, "{}")
        val id = parseJson(raw)?.obj("session")?.str("id")
        """{"type":"local","text":"sid=$id"}"""
    }
    val runner = HookRunner(source, executor)
    val session = HookSession(id = "sess-abc", activeHardModules = listOf("probe"))

    val result = runner.input(session, "x", history = listOf(Message("user", "hi")))
    eq("runner: data.session 拿到当轮会话", "sid=sess-abc", result.text)
}

/** 「用了哪个模块」的推断：单模块能确定，多模块只能 unknown；注入相似度后能出 similarity 档。 */
private fun usageInferenceTests() {
    val none = UsageInference().infer(emptyList())
    eq("infer: 没加载模块时 used 为空", null, none.used)
    eq("infer: 原因 none", "none", none.reason)

    val single = UsageInference().infer(listOf("local_calc"))
    eq("infer: 单模块即 used", "local_calc", single.used)
    eq("infer: 原因 single", "single", single.reason)

    val multiple = UsageInference().infer(listOf("local_calc", "no_fluff"))
    eq("infer: 多模块无法判断", null, multiple.used)
    eq("infer: 原因 multiple", "multiple", multiple.reason)

    // B1：注入相似度后，取各模块最高分写进 Result.similarity
    val withSim = UsageInference({ _, module -> if (module == "b") 0.9f else 0.4f })
    val r = withSim.infer(listOf("a", "b"), "查询")
    eq("infer: 相似度取各模块最高分", 0.9f, r.similarity)
    eq("infer: 多模块仍 unknown", null, r.used)
    eq("infer: 无相似度时 similarity 为 null", null, UsageInference().infer(listOf("a")).similarity)
}

/** 前缀 = 强制指令：剥前缀后再入模，落库仍用原文（调用方保存的那个字符串）。 */
private fun prefixTests() {
    var seen = ""
    val novel = pkg("skill_novel", listOf("input"), prefix = "小说")
    val twin = pkg("twin", listOf("input"), prefix = "小说")
    val source = ModuleRegistry.of(listOf(novel, twin))
    val executor = CountingExecutor { _, input, _ ->
        seen = parseJson(input)?.str("text") ?: ""
        """{"type":"pass","text":""}"""
    }
    val runner = HookRunner(source, executor)
    val session = HookSession(id = "s", activeHardModules = listOf("skill_novel"))

    val original = "小说：写一段雨夜"
    val forced = runner.input(session, original)
    eq("prefix: 去前缀后入模", "写一段雨夜", seen)
    eq("prefix: 组包文本不含前缀", "写一段雨夜", forced.text)
    eq("prefix: 原文变量不变", "小说：写一段雨夜", original)
    check("prefix: 留下强制轨迹", runner.lastTrace().any { it.tag == "prefix" })

    runner.input(session, "小说:英文冒号也算")
    eq("prefix: 英文冒号也识别", "英文冒号也算", seen)

    runner.clearTrace()
    runner.input(session, "帮我写个故事")
    eq("prefix: 无前缀时原样入模", "帮我写个故事", seen)
    eq("prefix: 无前缀时没有强制轨迹", 0, runner.lastTrace().count { it.tag == "prefix" })

    runner.clearTrace()
    val both = HookSession(id = "s", activeHardModules = listOf("skill_novel", "twin"))
    runner.input(both, "小说：歧义")
    eq(
        "prefix: 同前缀取第一个",
        "skill_novel",
        runner.lastTrace().firstOrNull { it.tag == "prefix" }?.module
    )
}

/**
 * SESSION.md §3：HookSession 新加 turnId / degraded 两字段。
 * 默认值兜底（向后兼容）；且两者不进 toJson（模块面不变）。
 */
private fun hookSessionNewFieldTests() {
    val s = HookSession(id = "s")
    eq("HookSession: turnId 默认 null", null, s.turnId)
    eq("HookSession: degraded 默认 false", false, s.degraded)

    val s2 = HookSession(id = "s", turnId = "c#1", degraded = true)
    eq("HookSession: 显式 turnId", "c#1", s2.turnId)
    eq("HookSession: 显式 degraded", true, s2.degraded)

    // 不进模块面：toJson 里不出现 turnId / degraded
    val json = s2.toJson().encode()
    check("HookSession: toJson 不含 turnId", "turnId" !in json, json)
    check("HookSession: toJson 不含 degraded", "degraded" !in json, json)
}

/**
 * B0：`OutputReport`（输出侧报告，`OUTPUT.md` §4.3）。
 * 只验结构层不变式：默认占位值 + `usedSource` 优先级。B 侧逻辑后续再接。
 */
private fun outputReportTests() {
    val r = OutputReport()
    eq("OutputReport: 默认 turnId null", null, r.turnId)
    eq("OutputReport: 默认 rewritten false", false, r.rewritten)
    eq("OutputReport: 默认 usedSource none", OutputReport.SOURCE_NONE, r.usedSource)

    eq("OutputReport: strongest 优先 similarity", OutputReport.SOURCE_SIMILARITY,
        OutputReport.strongest("route", "similarity", "none"))
    eq("OutputReport: strongest 无 similarity 时取 inference", OutputReport.SOURCE_INFERENCE,
        OutputReport.strongest("inference", "route"))
    eq("OutputReport: strongest 非法值被忽略", OutputReport.SOURCE_ROUTE,
        OutputReport.strongest("bogus", "route"))
    eq("OutputReport: 全非法回落 none", OutputReport.SOURCE_NONE,
        OutputReport.strongest("bogus", null))
}

/**
 * B2：输出侧 `Notice` 优先级（`OUTPUT.md` §4.2）。
 * 同时发生 `FormatNotMet` 与 `RemediationFailed` 时，只留优先级更高的 `RemediationFailed`。
 */
private fun noticePriorityTests() {
    val notMet = Notice.FormatNotMet("skill_code")
    val failed = Notice.RemediationFailed("timeout")

    eq("notice: FormatNotMet+RemediationFailed → RemediationFailed（更高）", failed,
        NoticePriority.highestOutput(notMet, failed))
    eq("notice: 全候选取最高 OutputDegraded", Notice.OutputDegraded("open"),
        NoticePriority.highestOutput(Notice.OutputDegraded("open"), notMet, failed, Notice.OutputFallback))
    eq("notice: 只有 FormatNotMet → FormatNotMet", notMet,
        NoticePriority.highestOutput(notMet))
    eq("notice: 无候选 → null", null, NoticePriority.highestOutput(null, null))
    eq("notice: 输入侧不参与输出侧优先级", failed,
        NoticePriority.highestOutput(Notice.AttachmentsSkipped(Notice.AttachmentsSkipped.Reason.UNSUPPORTED, 2), notMet, failed))
}

/**
 * SESSION.md §4：熔断状态机（纯逻辑，`CircuitBreakerState`）。
 * 不依赖真机/异常——直接喂事件验证阈值、半开、命中清零、empty 不重置。
 */
private fun circuitBreakerStateTests() {
    val t0 = 1_000L
    val h = CircuitBreakerState.HALF_OPEN_MILLIS

    eq("breaker: 初始未熔断", false, CircuitBreakerState().isDegraded(t0))
    eq("breaker: 1 次失败未到阈值", false, CircuitBreakerState().recordFailure(t0).isDegraded(t0))

    // 连续 2 次 → 熔断
    val tripped = CircuitBreakerState()
        .recordFailure(t0)
        .recordFailure(t0 + 1_000)
    eq("breaker: 连续 2 次即熔断", true, tripped.isDegraded(t0 + 2_000))

    // 半开：超过半开窗口后放探测请求
    eq("breaker: 半开窗口内仍熔断", true, tripped.isDegraded(t0 + 2_000))
    eq("breaker: 超半开窗口则放行", false, tripped.isDegraded(t0 + 2_000 + h))

    // hit 清零
    eq("breaker: 命中清零后未熔断", false, tripped.clear().isDegraded(t0 + h + 1))

    // empty/below_min 不重置也不计数：状态不变（调用方只在 hit 时 clear、只在 error 时 record）
    val afterOne = CircuitBreakerState().recordFailure(t0)
    eq("breaker: empty 不重置计数", 1, afterOne.count)
    eq("breaker: empty 不算失败", false, afterOne.isDegraded(t0))

    // 路由 reason → 事件映射（HH2）
    check("breaker: reason=error 进 ROUTE_REASONS", "error" in CircuitBreakerState.ROUTE_REASONS)
    check("breaker: reason=empty 不进", "empty" !in CircuitBreakerState.ROUTE_REASONS)
    check("breaker: reason=below_min 不进", "below_min" !in CircuitBreakerState.ROUTE_REASONS)
    check("breaker: route_error 进 CIRCUIT_EVENTS", "route_error" in CircuitBreakerState.CIRCUIT_EVENTS)
    check("breaker: remediate_failed 不进", "remediate_failed" !in CircuitBreakerState.CIRCUIT_EVENTS)
}

/**
 * 硬约束 4：有 tool_calls 的轮次不跑钩子 B。
 * 用 ChatEngine 跑一个「每轮都冒工具调用」的流，统计模块被以 phase=b 调用的次数。
 */
private fun toolTurnSkipsHookBTests() {
    val source = ModuleRegistry.of(listOf(pkg("fmt", listOf("output"))))
    var phaseBCalls = 0
    val executor = JsExecutor { _, inputJson, _ ->
        if (parseJson(inputJson)?.str("phase") == "b") phaseBCalls++
        """{"type":"rewrite","text":"不该发生"}"""
    }
    val dispatcher = ModuleDispatcher(
        source = source,
        executor = executor,
        bridges = GatedHostBridge.factory(source, AuditLog(), { null })
    )
    val engine = ChatEngine(
        dispatcher = dispatcher,
        builder = RequestBuilder(source),
        transport = ChatTransport { _, onLine ->
            onLine(
                """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","function":{"name":"calc","arguments":"{}"}}]}}]}"""
            )
            StreamOutcome.success()
        },
        tools = ToolRunner { _, _ -> "{}" }
    )
    val result = engine.runTurn(
        HookSession(id = "s", activeHardModules = listOf("fmt"), maxToolRounds = 2),
        "hi"
    )
    check("engine: 全是工具轮时被截断", result is TurnResult.Truncated, "实际 ${result::class.simpleName}")
    eq("hookB: 工具轮次一次都没 dispatchOutput", 0, phaseBCalls)
}
