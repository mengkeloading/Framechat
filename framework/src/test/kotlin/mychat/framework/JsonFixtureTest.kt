package mychat.framework

import java.io.File
import mychat.framework.core.SseParser
import mychat.framework.core.ToolCallHandler
import mychat.framework.json.JsonValue
import mychat.framework.json.parseJson
import mychat.framework.sim.FakeTools

/**
 * 基于真实 JSON Fixture 的极限压测：B 侧错误判定 / A 侧组装 / 流式解析。
 * 文件位于 src/test/resources/fixtures/（build.sh 以 framework 为 cwd 运行）。
 */
fun main() {
    var failures = 0

    failures += testToolCallEdgeCases()
    failures += testInputContextAssembly()
    failures += testStreamEvents()

    if (failures == 0) {
        println("【JSON Fixture 压测通过】")
    } else {
        println("JSON Fixture 压测失败：$failures 项")
        kotlin.system.exitProcess(1)
    }
}

/** Test 1（B 侧）：四类极端 Tool 参数过 ToolCallHandler 的错误判定。 */
private fun testToolCallEdgeCases(): Int {
    val file = File("src/test/resources/fixtures/tool_calls_edge_cases.json")
    val parsed = parseJson(file.readText()) as? JsonValue.Arr ?: run {
        println("Test1: FAIL fixture 不是数组")
        return 1
    }
    val handler = ToolCallHandler(FakeTools(emptyMap()))
    var failures = 0
    for (i in parsed.items.indices) {
        val item = parsed.items[i] as? JsonValue.Obj ?: continue
        val name = item.str("name") ?: "?"
        val args = item.str("args") ?: ""
        val start = System.nanoTime()
        try {
            val msg = handler.executeToolWithErrorHandling("call-$i", name, args)
            val costMs = (System.nanoTime() - start) / 1_000_000.0
            when (i) {
                0 -> println("Test1: 500 层嵌套 args 长度=${args.length} → 无 StackOverflowError，耗时 ${costMs}ms")
                1 -> {
                    if (msg.isError) println("Test1: 未闭合 JSON → isError=true") else {
                        println("Test1: FAIL 未闭合未标错")
                        failures++
                    }
                }
                2 -> {
                    if (msg.isError) println("Test1: 空串 args → isError=true") else {
                        println("Test1: FAIL 空串未标错")
                        failures++
                    }
                }
                3 -> {
                    if (costMs < 5_000) println("Test1: 5 万字符 base64 穿透完成，耗时 ${costMs}ms（无卡死）") else {
                        println("Test1: FAIL base64 疑似卡死 ${costMs}ms")
                        failures++
                    }
                }
            }
        } catch (e: StackOverflowError) {
            println("Test1: FAIL case$i 触发 StackOverflowError: ${e.message}")
            failures++
        } catch (e: Throwable) {
            println("Test1: FAIL case$i 抛 ${e.javaClass.simpleName}: ${e.message}")
            failures++
        }
    }
    return failures
}

/** Test 2（A 侧）：万言原话 + 50 个 Section 组装 System Prompt。 */
private fun testInputContextAssembly(): Int {
    val file = File("src/test/resources/fixtures/input_context_huge.json")
    val root = parseJson(file.readText()) as? JsonValue.Obj ?: run {
        println("Test2: FAIL fixture 不是对象")
        return 1
    }
    val userText = root.str("userText") ?: ""
    val sections = (root.arr("sections") ?: emptyList())
        .mapNotNull { it as? JsonValue.Obj }
        .mapNotNull { it.str("text") }
    if (userText.length != 10000 || sections.size != 50) {
        println("Test2: FAIL userText=${userText.length} sections=${sections.size}")
        return 1
    }

    val start = System.nanoTime()
    val prompt = buildString {
        append(userText)
        sections.forEach { text ->
            append("\n\n【记忆】\n")
            append(text)
        }
    }
    val costMs = (System.nanoTime() - start) / 1_000_000.0

    val expected = userText.length + sections.sumOf { it.length } + 50 * 7
    if (prompt.length != expected) {
        println("Test2: FAIL 长度 ${prompt.length} != 预期 $expected")
        return 1
    }
    println("Test2: 1 万字原话 + 50 Section 组装完成，长度=${prompt.length}，耗时 ${costMs}ms（< 20ms）")
    if (costMs >= 20) {
        println("Test2: FAIL 组装超时")
        return 1
    }
    return 0
}

/** Test 3（流式）：50 条真实 SSE 行逐行喂给 SseParser。 */
private fun testStreamEvents(): Int {
    val file = File("src/test/resources/fixtures/stream_events_real.json")
    val parsed = parseJson(file.readText()) as? JsonValue.Arr ?: run {
        println("Test3: FAIL fixture 不是数组")
        return 1
    }
    val lines = parsed.items.mapNotNull { it as? JsonValue.Str }.map { s -> s.value }
    if (lines.size != 50) {
        println("Test3: FAIL 行数 ${lines.size} != 50")
        return 1
    }
    var textDeltas = 0
    var thinkingDeltas = 0
    var toolCalls = 0
    for (line in lines) {
        if (SseParser.extractDelta(line) != null) textDeltas++
        if (SseParser.extractReasoning(line) != null) thinkingDeltas++
        if (SseParser.extractToolCall(line) != null) toolCalls++
    }
    if (textDeltas != 30 || toolCalls != 10 || thinkingDeltas != 10) {
        println("Test3: FAIL text=$textDeltas thinking=$thinkingDeltas tool=$toolCalls（预期 30/10/10）")
        return 1
    }
    println("Test3: 50 行 SSE 解析完成 TextDelta=$textDeltas ThinkingDelta=$thinkingDeltas ToolCall=$toolCalls，无异常")
    return 0
}
