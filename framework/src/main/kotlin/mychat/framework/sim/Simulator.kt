package mychat.framework.sim

import mychat.framework.core.ChatEngine
import mychat.framework.core.RequestBuilder
import mychat.framework.core.TurnResult
import mychat.framework.entity.OutputReport
import mychat.framework.hook.AuditLog
import mychat.framework.hook.GatedHostBridge
import mychat.framework.hook.HookSession
import mychat.framework.hook.JsExecutor
import mychat.framework.hook.ModuleDispatcher
import mychat.framework.hook.ModuleRegistry
import mychat.framework.session.CircuitBreakerState

/**
 * 可运行骨架的"驱动层"：用假实现组一条 A→B 轮次，返回可观测的 [SimResult]。
 *
 * 这是给后续填内容的壳——现在跑通的是**空模块**（`chain.isEmpty()` 直通，
 * `dispatchInput`/`dispatchOutput` 都 return Pass/Rewrite 不注入），所以骨架验证的是
 * 传输 → 工具循环 → `OutputReport` → 熔断 这条纵向链路，不是各模块的注入内容。
 * 填内容 = 往 [FakeTransport] 里放真 SSE、往 [Simulator.source] 里放真模块，骨架不动。
 */
class Simulator(
    private val clock: SimClock = FixedClock(0),
    private val ids: TurnIdGen = MemTurnIdGen(),
) {

    /** 空模块源：只当"没启用任何模块"跑骨架。填内容时换成真 `ModuleRegistry`。 */
    val source = ModuleRegistry.of(emptyList())

    private val dispatcher = ModuleDispatcher(
        source = source,
        // 空模块时不会真调到执行器；给个直通桩防 NPE
        executor = JsExecutor { _, _, _ -> """{"type":"pass"}""" },
        bridges = GatedHostBridge.factory(source, AuditLog(), { null }),
    )

    /** 跑一条轮次。`lines` 是预置 SSE；`toolResults` 是各工具名的固定回包。 */
    fun runTurn(
        conversationId: String,
        input: String,
        lines: List<String>,
        toolResults: Map<String, String> = emptyMap(),
    ): SimResult {
        val turnId = ids.next(conversationId)
        val engine = ChatEngine(
            dispatcher = dispatcher,
            builder = RequestBuilder(source),
            transport = FakeTransport(lines),
            tools = FakeTools(toolResults),
        )
        val session = HookSession(id = conversationId, turnId = turnId)
        val turn = engine.runTurn(session, input)
        val report = OutputReport(
            turnId = turnId,
            rewritten = turn is TurnResult.Reply && turn.rewritten,
        )
        return SimResult(turn = turn, report = report, circuit = CircuitBreakerState(), turnId = turnId)
    }

    /** 喂一次路由结果进熔断（`reason` → 是否记失败），返回新状态。骨架里驱动 [CircuitBreakerState]。 */
    fun feedRoute(circuit: CircuitBreakerState, reason: String): CircuitBreakerState =
        if (reason in CircuitBreakerState.ROUTE_REASONS) circuit.recordFailure(clock.now()) else circuit
}

/** 一条轮次跑完的可观测结果。骨架验证的就是这些字段的取值。 */
data class SimResult(
    val turn: TurnResult,
    val report: OutputReport,
    val circuit: CircuitBreakerState,
    val turnId: String,
)
