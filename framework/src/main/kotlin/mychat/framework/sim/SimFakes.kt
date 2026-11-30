package mychat.framework.sim

import mychat.framework.core.ChatTransport
import mychat.framework.core.StreamOutcome
import mychat.framework.core.ToolRunner
import mychat.framework.hook.ModuleManifest
import mychat.framework.hook.ModulePackage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 假实现层：给 [Simulator] 喂确定的输入、返回确定的输出，CI 里不碰网络 / 模型 / 设备。
 * 每个 fake 都是端口（[ChatTransport] / [ToolRunner] / [SimClock] / [TurnIdGen]）的可测替身。
 */

/** 预置一批 SSE 行，按序喂给回调。要"流"就放多行；要"工具轮次"就放 tool_calls 行。 */
class FakeTransport(private val lines: List<String>) : ChatTransport {
    private var calls = 0
    private var lastBody = ""
    /** 被调用的次数（工具轮次 = 调用轮数 - 1）。 */
    val invocations: Int get() = calls

    /** 最近一次收到的请求体（JSON 串）。A 侧注入的 system 提示词就在这里面，用来断言。 */
    val requestBody: String get() = lastBody

    override fun stream(bodyJson: String, onLine: (String) -> Unit): StreamOutcome {
        calls++
        lastBody = bodyJson
        lines.forEach(onLine)
        return StreamOutcome.success()
    }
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

/** 按工具名返回固定 JSON；未登记的名字返回 `{"INVALID_JSON"}` 形态（B0 契约）。 */
class FakeTools(private val results: Map<String, String> = emptyMap()) : ToolRunner {
    override fun execute(name: String, argsJson: String): String =
        results[name] ?: """{"INVALID_JSON":$argsJson}"""
}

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
