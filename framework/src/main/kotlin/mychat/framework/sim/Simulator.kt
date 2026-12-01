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
import mychat.framework.hook.ModulePackage
import mychat.framework.hook.Message
import mychat.framework.hook.UsageInference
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
    /** 启用的模块（填内容时换成真模块）；空 = 不注入。 */
    private val modules: List<ModulePackage> = emptyList(),
    /** B1：相似度取证（query, moduleText) -> score）；注入后 OutputReport 落 similarity 档。 */
    private val similarity: ((String, String) -> Float)? = null,
) {

    /** 模块源：空模块时 `chain`/`selected` 都空 → 直通不注入。 */
    val source: ModuleRegistry = ModuleRegistry.of(modules)

    private val dispatcher = ModuleDispatcher(
        source = source,
        // 空模块时不会真调到执行器；给个直通桩防 NPE
        executor = JsExecutor { _, _, _ -> """{"type":"pass"}""" },
        bridges = GatedHostBridge.factory(source, AuditLog(), { null }),
    )

    /** 跑一条轮次。`rounds` 是预置多轮流（每次 transport 调用取下一轮）；
     *  `toolResults` 是各工具名的固定回包；`selected`/`activeHardModules` 模拟 App 侧路由。 */
    fun runTurn(
        conversationId: String,
        input: String,
        rounds: List<List<String>>,
        toolResults: Map<String, String> = emptyMap(),
        selected: Set<String> = emptySet(),
        activeHardModules: List<String> = emptyList(),
    ): SimResult {
        val turnId = ids.next(conversationId)
        val transport = FakeTransport(rounds)
        val tools = FakeTools(toolResults)
        val toolMessages = mutableListOf<Message>()
        val engine = ChatEngine(
            dispatcher = dispatcher,
            builder = RequestBuilder(source),
            transport = transport,
            tools = tools,
            onToolMessage = { toolMessages += it },
        )
        val session = HookSession(
            id = conversationId,
            activeHardModules = activeHardModules,
            turnId = turnId,
        )
        val turn = engine.runTurn(session, input, selected = selected)
        // B1：相似度取证→ OutputReport；有分则落 similarity 档 + usedScore，否则回落 none
        val inference = UsageInference(similarity).infer(activeHardModules, input)
        val report = OutputReport.forTurn(
            turnId = turnId,
            rewritten = turn is TurnResult.Reply && turn.rewritten,
            similarityScore = inference.similarity?.toDouble(),
            toolErrors = tools.invalidArgs,
        )
        return SimResult(
            turn = turn,
            report = report,
            circuit = CircuitBreakerState(),
            turnId = turnId,
            requestBody = transport.requestBody,
            tools = tools,
            invocations = transport.invocations,
            toolMessages = toolMessages.toList(),
        )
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
    /** 本轮发给传输层的请求体（JSON），A 侧注入的 system 提示词在里头，用于断言。 */
    val requestBody: String = "",
    /** 工具执行记录（次数 / 参数），用于断言工具回环。 */
    val tools: FakeTools? = null,
    /** 传输层被调用的次数（工具回环的轮数）。 */
    val invocations: Int = 0,
    /** 工具结果消息（含 isError 标记），用于断言 B19。 */
    val toolMessages: List<Message> = emptyList(),
)
