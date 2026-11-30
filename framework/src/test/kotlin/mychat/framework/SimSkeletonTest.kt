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

private val textLine = "data: {\"choices\":[{\"delta\":{\"content\":\"你好，世界\"}}]}"

fun main() {
    val sim = Simulator()

    // 场景 1：单条文本回复（空模块直通 → 假 transport 喂正文 → Reply）
    val r1 = sim.runTurn("c1", "写个 hello world", listOf(textLine))
    check("sim: 正文轮次得到 Reply", r1.turn is TurnResult.Reply, "实际 ${r1.turn::class.simpleName}")
    eq("sim: Reply 正文 = 假 transport 喂的内容", "你好，世界", (r1.turn as? TurnResult.Reply)?.text)
    eq("sim: OutputReport.turnId 已填", "c1#1", r1.report.turnId)
    eq("sim: 空模块不触发改写", false, r1.report.rewritten)
    eq("sim: 初始熔断未降级", false, r1.circuit.isDegraded(0))

    // 场景 2：turnId 会话内递增
    val r2 = sim.runTurn("c1", "再来一条", listOf(textLine))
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
        lines = listOf(textLine),
        selected = setOf("fake_module"),
        activeHardModules = listOf("fake_module"),
    )
    check(
        "sim: 选中模块后 system 提示词含 inject 文本",
        r5.requestBody.contains(injectText),
        "requestBody 未包含 " + injectText,
    )

    // 场景 6：空模块——不选任何模块时，system 提示词不含该文本
    val r6 = Simulator().runTurn("c6", "随便聊聊", listOf(textLine))
    check(
        "sim: 空模块不注入，system 提示词不含 inject 文本",
        !r6.requestBody.contains(injectText),
    )

    println()
    println("PASS $passed / ${passed + failures.size}")
    if (failures.isNotEmpty()) {
        failures.forEach { println("  - $it") }
        exitProcess(1)
    }
}

private fun CircuitBreakerFresh() = mychat.framework.session.CircuitBreakerState()
