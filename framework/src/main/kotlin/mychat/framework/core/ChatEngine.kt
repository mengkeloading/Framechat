package mychat.framework.core

import mychat.framework.hook.Attachment
import mychat.framework.hook.HookAResult
import mychat.framework.hook.HookBResult
import mychat.framework.hook.HookSession
import mychat.framework.hook.Message
import mychat.framework.hook.ModuleDispatcher

/** 只负责把一轮流式行喂回来；网络细节（provider、鉴权、重试）留在 App 侧。 */
fun interface ChatTransport {
    fun stream(bodyJson: String, onLine: (String) -> Unit): StreamOutcome
}

data class StreamOutcome(val ok: Boolean, val error: String? = null) {
    companion object {
        fun success(): StreamOutcome = StreamOutcome(true)

        fun failure(error: String): StreamOutcome = StreamOutcome(false, error)
    }
}

/** 执行模型请求的工具调用。失败也要返回 JSON，交给模型自愈。 */
fun interface ToolRunner {
    fun execute(name: String, argsJson: String): String
}

sealed interface TurnResult {
    /** 钩子 A 本地短路：没有发请求（也不可能有工具调用）。 */
    data class Local(val text: String, val hadToolCalls: Boolean = false) : TurnResult

    data class Reply(
        val text: String,
        val rewritten: Boolean,
        val rounds: Int,
        /** B3：本轮工具循环是否执行过 tool_calls（驱动 App 侧 toolTurn 判定）。 */
        val hadToolCalls: Boolean = false
    ) : TurnResult

    /** 工具轮次达到上限，对话中断。 */
    data class Truncated(val text: String, val rounds: Int, val hadToolCalls: Boolean = false) : TurnResult

    data class Failed(val message: String, val retryable: Boolean, val hadToolCalls: Boolean = false) : TurnResult
}

/**
 * 一轮对话的编排：钩子 A → 组包 → 流式 → 工具循环 → 钩子 B。
 * 不做持久化、不做 UI 状态机 —— 这两件事属于 App。
 */
/** 工具结果因参数残缺回传 `{"INVALID_JSON": raw}` 的前缀（B19 判定依据）。 */
private const val INVALID_JSON_PREFIX = """{"INVALID_JSON":"""

class ChatEngine(
    private val dispatcher: ModuleDispatcher,
    private val builder: RequestBuilder,
    private val transport: ChatTransport,
    private val tools: ToolRunner,
    /** 测试接缝：工具结果消息构造完成后回调（含 isError）。 */
    private val onToolMessage: ((Message) -> Unit)? = null,
) {

    fun runTurn(
        session: HookSession,
        userInput: String,
        history: List<Message> = emptyList(),
        attachments: List<Attachment> = emptyList(),
        onDelta: (String) -> Unit = {},
        /** 本轮被前缀/路由选中的模块 id；框架不自决，由调用方（App 侧路由）传入。 */
        selected: Set<String> = emptySet(),
        forced: Boolean = false,
    ): TurnResult {
        val hookA = dispatcher.dispatchInput(session, userInput, history, attachments, selected, forced)
        if (hookA is HookAResult.Local) return TurnResult.Local(hookA.text)

        val effectiveInput = hookA.text.ifEmpty { userInput }
        val extra = (hookA as? HookAResult.Context)?.extra

        val transcript = history.toMutableList()
        transcript += Message("user", effectiveInput)
        var lastText = ""
        var round = 0
        var hadToolCalls = false

        while (true) {
            if (round >= session.maxToolRounds) {
                return TurnResult.Truncated(lastText, round, hadToolCalls)
            }
            round++

            val historyForRound = if (round == 1) history else transcript.toList()
            val userForRound = if (round == 1) effectiveInput else null
            val built = builder.build(
                session = session,
                history = historyForRound,
                userInput = userForRound,
                hookAExtra = extra,
                pendingToolMessages = emptyList(),
                attachments = attachments
            )

            val collector = ReplyCollector()
            val outcome = try {
                transport.stream(built.body.encode()) { line ->
                    collector.accept(line)
                    SseParser.extractDelta(line)?.let(onDelta)
                }
            } catch (e: Exception) {
                return TurnResult.Failed(ErrorMapper.map(e.message), retryable = true, hadToolCalls = hadToolCalls)
            }
            if (!outcome.ok) {
                return TurnResult.Failed(
                    ErrorMapper.map(outcome.error),
                    retryable = ErrorMapper.retryable(outcome.error),
                    hadToolCalls = hadToolCalls
                )
            }

            val content = collector.content()
            lastText = content
            val calls = collector.toolCalls()

            if (calls.isEmpty()) {
                val hookB = dispatcher.dispatchOutput(
                    session = session,
                    rawText = content,
                    input = effectiveInput,
                    history = transcript,
                    attachments = attachments
                )
                val finalText = if (hookB is HookBResult.Rewrite) hookB.text else content
                return TurnResult.Reply(finalText, hookB is HookBResult.Rewrite, round, hadToolCalls)
            }

            // 硬约束：带 tool_calls 的轮次不跑钩子 B，改写会断掉工具回环
            hadToolCalls = true
            transcript += Message("assistant", content, toolCalls = calls)
            for (call in calls) {
                val result = try {
                    tools.execute(call.name, call.argsJson)
                } catch (e: Exception) {
                    ErrorMapper.mapJsError(e.message)
                }
                val toolMessage = Message("tool", result, call.id, isError = result.startsWith(INVALID_JSON_PREFIX))
                onToolMessage?.invoke(toolMessage)
                transcript += toolMessage
            }
        }
    }
}
