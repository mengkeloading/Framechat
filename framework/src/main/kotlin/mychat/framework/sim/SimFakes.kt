package mychat.framework.sim

import mychat.framework.core.ChatTransport
import mychat.framework.core.StreamOutcome
import mychat.framework.core.ToolRunner
import mychat.framework.hook.ModuleManifest
import mychat.framework.hook.ModulePackage
import mychat.framework.json.JsonValue
import mychat.framework.json.parseJson
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 假实现层：给 [Simulator] 喂确定的输入、返回确定的输出，CI 里不碰网络 / 模型 / 设备。
 * 每个 fake 都是端口（[ChatTransport] / [ToolRunner] / [SimClock] / [TurnIdGen]）的可测替身。
 */

/**
 * 预置多轮流，按调用顺序返回：第 1 次 `stream` 拿 `responses[0]`，第 2 次拿 `responses[1]`……
 * 超出预设轮数时钳到最后一轮。要"工具轮次"就放 tool_calls 行，下一轮换纯文本。
 */
class FakeTransport(private val responses: List<List<String>>) : ChatTransport {
    private var calls = 0
    private var lastBody = ""
    /** 被调用的次数（工具轮次 = 调用轮数 - 1）。 */
    val invocations: Int get() = calls

    /** 最近一次收到的请求体（JSON 串）。A 侧注入的 system 提示词就在这里面，用来断言。 */
    val requestBody: String get() = lastBody

    override fun stream(bodyJson: String, onLine: (String) -> Unit): StreamOutcome {
        lastBody = bodyJson
        val round = responses.getOrElse(minOf(calls, responses.lastIndex)) { emptyList() }
        round.forEach(onLine)
        calls++
        return StreamOutcome.success()
    }
}

/**
 * 按工具名返回固定 JSON；未登记的名字返回 `{"INVALID_JSON"}` 形态（B0 契约）。
 * 记录调用次数与参数；**参数是残缺 JSON 时**（B0 契约）不崩、回传 `{"INVALID_JSON": raw}` 并记入 [invalidArgs]。
 */
class FakeTools(private val results: Map<String, String> = emptyMap()) : ToolRunner {
    /** 一次工具调用（名字 + 原样参数）。 */
    data class Call(val name: String, val argsJson: String)

    private val callsLog = mutableListOf<Call>()
    private val invalidLog = mutableListOf<String>()
    val callCount: Int get() = callsLog.size
    val calls: List<Call> get() = callsLog.toList()

    /** 收到残缺 JSON 参数、被回传 `{"INVALID_JSON": raw}` 的调用（`raw` 为原样参数）。 */
    val invalidArgs: List<String> get() = invalidLog.toList()

    override fun execute(name: String, argsJson: String): String {
        callsLog += Call(name, argsJson)
        // B0 契约：模型给的 arguments 残缺（非空且解析不了）→ 不崩、回传标记
        if (argsJson.isNotBlank() && parseJson(argsJson) == null) {
            invalidLog += argsJson
            return """{"INVALID_JSON":$argsJson}"""
        }
        return results[name] ?: """{"INVALID_JSON":$argsJson}"""
    }
}

/**
 * 造一条"模型要求调工具"的 SSE 行（OpenAI 形：`choices[0].delta.tool_calls[0].function`）。
 * 用框架自己的 JSON 编码器拼，保证 `arguments` 里的残缺串被正确转义，SseParser 能原样切回。
 */
fun toolCallSse(name: String, rawArgs: String, callId: String = "c1"): String {
    val payload = JsonValue.of(
        "choices" to JsonValue.array(listOf(
            JsonValue.of(
                "delta" to JsonValue.of(
                    "tool_calls" to JsonValue.array(listOf(
                        JsonValue.of(
                            "index" to JsonValue.Num(0.0),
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

/**
 * 固定的知识型假模块（sim 专用）。
 * - “when 条件”：`sampleQueries`（哪些话会路由命中它）；
 * - “inject 文本”：`SKILL.md`（`hooks = []`，不挂钩子，注入走框架的 SKILL.md 兑底）。
 * 选中后 `renderContext` 会把这段文本原样拼进 system 提示词。
 */
fun fakeModule(
    id: String = "fake_module",
    name: String = "测试模块",
    sampleQueries: List<String> = listOf("测试模块"),
    injectText: String = "【已加载技能】测试模块已生效",
): ModulePackage =
    ModulePackage(
        manifest = ModuleManifest(
            id = id,
            name = name,
            hooks = emptyList(),
            sampleQueries = sampleQueries,
        ),
        body = "",
        scripts = emptyMap(),
        references = mapOf("SKILL.md" to injectText),
    )

/** 固定时刻。验半开窗口用。 */
class FixedClock(private val t: Long) : SimClock {
    override fun now(): Long = t
}

/** 内存版 turn 序号（对应 App `SessionState`），重启即归零。 */
class MemTurnIdGen : TurnIdGen {
    private val seq = ConcurrentHashMap<String, AtomicInteger>()

    override fun next(conversationId: String): String {
        val n = seq.getOrPut(conversationId) { AtomicInteger(0) }.incrementAndGet()
        return "$conversationId#$n"
    }
}
