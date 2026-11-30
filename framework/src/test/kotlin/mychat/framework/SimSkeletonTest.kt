package mychat.framework

import mychat.framework.core.TurnResult
import mychat.framework.sim.Simulator
import mychat.framework.sim.fakeModule
import kotlin.system.exitProcess

private var passed = 0
private val failures = mutableListOf<String>()

private fun check(name: String, cond: Boolean, detail: String? = null) {
    if (cond) passed++ else {
        failures += name
        println("FAIL  $name" + (detail?.let { "  ($it)" } ?: ""))
    }
}

private fun eq(name: String, expected: Any?, actual: Any?) =
    check(name, expected == actual, "expected=$expected actual=$actual")

/** 纯文本回复的一行 SSE。 */
private val textLine = "data: {\"choices\":[{\"delta\":{\"content\":\"你好，世界\"}}]}"
private val textRound = listOf(listOf(textLine))

/** 模型要求调工具的一行 SSE（`test_tool`，参数 `{"result":"ok"}`）。 */
private val toolCallLine =
    "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\"," +
        "\"function\":{\"name\":\"test_tool\",\"arguments\":\"{\\\"result\\\":\\\"ok\\\"}\"}}]}}]}"

/** 预置的工具回包。 */
private val toolResults = mapOf("test_tool" to """{"result":"ok"}""")

fun main() {
    val sim = Simulator()

    // 场景 1：单条文本回复（空模块直通 → 假 transport 喂正文 → Reply）
    val r1 = sim.runTurn("c1", "写个 hello world", textRound)
    check("sim: 正文轮次得到 Reply", r1.turn is TurnResult.Reply, "实际 ${r1.turn::class.simpleName}")
    eq("sim: Reply 正文 = 假 transport 喂的内容", "你好，世界", (r1.turn as? TurnResult.Reply)?.text)
    eq("sim: OutputReport.turnId 已填", "c1#1", r1.report.turnId)
    eq("sim: 空模块不触发改写", false, r1.report.rewritten)
    eq("sim: 初始熔断未降级", false, r1.circuit.isDegraded(0))

    // 场景 2：turnId 会话内递增
    val r2 = sim.runTurn("c1", "再来一条", textRound)
    eq("sim: 同会话 turnId 递增到 #2", "c1#2", r2.turnId)

    // 场景 3：熔断——连续 2 次路由 error 触发，半开窗口内保持，超窗放行
    var c = r1.circuit
    c = sim.feedRoute(c, "error")            // 第 1 次
    check("sim: 1 次 error 未熔断", !c.isDegraded(0))
    c = sim.feedRoute(c, "error")            // 第 2 次
    check("sim: 连续 2 次 error 即熔断", c.isDegraded(0))
    check("sim: 半开窗口内仍熔断", c.isDegraded(0 + mychat.framework.session.CircuitBreakerState.HALF_OPEN_MILLIS - 1))
    check("sim: 超半开窗口则放行", !c.isDegraded(mychat.framework.session.CircuitBreakerState.HALF_OPEN_MILLIS))

    // 场景 4：非 error 的 reason 不进熔断
    val c2 = sim.feedRoute(CircuitBreakerFresh(), "empty")
    check("sim: empty 不熔断", !c2.isDegraded(0))
    eq("sim: empty 不计入", 0, c2.count)

    // 场景 5：模块注入——选中 FakeModule 后，system 提示词含固定 inject 文本
    val injectText = "【已加载技能】测试模块已生效"
    val simWithModule = Simulator(modules = listOf(fakeModule()))
    val r5 = simWithModule.runTurn(
        conversationId = "c5",
        input = "帮我看看测试模块",
        rounds = textRound,
        selected = setOf("fake_module"),
        activeHardModules = listOf("fake_module"),
    )
    check(
        "sim: 选中模块后 system 提示词含 inject 文本",
        r5.requestBody.contains(injectText),
        "requestBody 未包含 " + injectText,
    )

    // 场景 6：空模块——不选任何模块时，system 提示词不含该文本
    val r6 = Simulator().runTurn("c6", "随便聊聊", textRound)
    check(
        "sim: 空模块不注入，system 提示词不含 inject 文本",
        !r6.requestBody.contains(injectText),
    )

    // 场景 7：工具回环——第 1 轮模型要求调工具，第 2 轮给最终答案
    //   带 tool_calls 的轮次不跑钩子 B（硬约束），但最终 OutputReport 仍要成立（③⑥⑦）
    val r7 = sim.runTurn(
        "c7", "用工具算一下",
        rounds = listOf(listOf(toolCallLine), textRound[0]),
        toolResults = toolResults,
    )
    check("tool: 工具轮次后得到最终 Reply", r7.turn is TurnResult.Reply, "实际 ${r7.turn::class.simpleName}")
    eq("tool: 最终正文来自第 2 轮", "你好，世界", (r7.turn as? TurnResult.Reply)?.text)
    eq("tool: 工具被调用 1 次", 1, r7.tools?.callCount)
    eq("tool: 调用的是 test_tool", "test_tool", r7.tools?.calls?.firstOrNull()?.name)
    eq("tool: 带 tool_calls 的轮次 B 侧未改写(rewritten=false)", false, r7.report.rewritten)
    check("tool: 带 tool_calls 后 OutputReport 仍非空(③⑥⑦)", !r7.report.turnId.isNullOrBlank())

    // 场景 8：轮次上限——连续 4 轮都要工具（maxToolRounds 默认 3）→ Truncated
    val r8 = sim.runTurn(
        "c8", "连续要工具",
        rounds = List(4) { listOf(toolCallLine) },
        toolResults = toolResults,
    )
    check("truncated: 结果是 Truncated", r8.turn is TurnResult.Truncated, "实际 ${r8.turn::class.simpleName}")
    eq("truncated: rounds 计数 = 3（撞上 maxToolRounds）", 3, (r8.turn as? TurnResult.Truncated)?.rounds)
    eq("truncated: 传输层被调用 3 次", 3, r8.invocations)
    eq("truncated: 工具被调用 3 次", 3, r8.tools?.callCount)

    println()
    println("PASS $passed / ${passed + failures.size}")
    if (failures.isNotEmpty()) {
        failures.forEach { println("  - $it") }
        exitProcess(1)
    }
}

private fun CircuitBreakerFresh() = mychat.framework.session.CircuitBreakerState()
