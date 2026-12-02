package mychat.framework.memory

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

/** 手工构造单位向量：余弦 = 点积。 */
private fun vec(vararg xs: Float): FloatArray {
    val v = floatArrayOf(*xs)
    val norm = Math.sqrt(v.sumOf { it.toDouble() * it.toDouble() }).toFloat()
    if (norm > 0f) for (i in v.indices) v[i] = v[i] / norm
    return v
}

private fun tag(id: String, vararg xs: Float) = TagRecord(id, id, null, vec(*xs))

fun main() {
    strategyTests()

    if (failures.isEmpty()) {
        println("PASS $passed / $passed")
        exitProcess(0)
    }
    failures.forEach { println("FAILED: $it") }
    exitProcess(1)
}

private fun strategyTests() {
    val kotlin = tag("kotlin", 1f, 0f, 0f)
    val flutter = tag("flutter", 0f, 1f, 0f)

    // 极端用例 1：上一轮 Kotlin，本轮「晚上吃火锅」——不得合并到 Kotlin
    val hotpot = vec(0.1f, 0.1f, 0.9899494937f)
    val p1 = Tagger.plan(
        inputText = "晚上吃火锅",
        outputText = "火锅配毛肚最好吃",
        query = hotpot,
        subQuery = hotpot,
        prevInput = vec(1f, 0f, 0f),
        tags = listOf(kotlin),
    )
    check("突变用例 1：火锅不得合并到 Kotlin", p1.main is TagDecision.Create, p1.main.toString())
    eq("突变用例 1：新建名", "晚上吃火锅", (p1.main as? TagDecision.Create)?.name)
    eq("突变用例 1：突变标记", true, p1.mutated)
    eq("突变用例 1：副标签并入主话题", SubDecision.None, p1.sub)

    // 同话题轮次：余弦 0.9 ≥ 0.80，归入 Kotlin，且不算突变
    val sameTopic = vec(0.9f, 0.4358898943f, 0f)
    val p1b = Tagger.plan(
        inputText = "再教我一个 Kotlin 的扩展函数",
        outputText = "Kotlin 的空安全",
        query = sameTopic,
        subQuery = vec(1f, 0f, 0f),
        prevInput = vec(1f, 0f, 0f),
        tags = listOf(kotlin),
    )
    check("同话题轮次归入 Kotlin", p1b.main is TagDecision.Assign, p1b.main.toString())
    eq("同话题轮次 id", "kotlin", (p1b.main as? TagDecision.Assign)?.tagId)
    eq("同话题轮次不突变", false, p1b.mutated)
    eq("同话题轮次副标签并入主话题", SubDecision.None, p1b.sub)

    // 极端用例 2：上一轮 Kotlin，本轮「Rust 的所有权」——新建 Rust 主标签 + tag_links
    val rust = vec(0.2f, 0.9797958971f, 0f)
    val p2 = Tagger.plan(
        inputText = "Rust 的所有权模型",
        outputText = "Rust 的所有权跟 Kotlin 的空安全有点像",
        query = rust,
        subQuery = vec(1f, 0f, 0f),
        prevInput = vec(1f, 0f, 0f),
        tags = listOf(kotlin),
    )
    check("突变用例 2：新建 Rust 主标签", p2.main is TagDecision.Create, p2.main.toString())
    eq("突变用例 2：新建名", "Rust", (p2.main as? TagDecision.Create)?.name)
    eq("突变用例 2：突变标记", true, p2.mutated)
    check("突变用例 2：副标签关联到 Kotlin 标签", p2.sub is SubDecision.Link, p2.sub.toString())
    eq("突变用例 2：关联目标", "kotlin", (p2.sub as? SubDecision.Link)?.tagId)

    // 主标签归入 Kotlin、副候选贴近另一个现有标签：tag_links 关联 Flutter
    val p3 = Tagger.plan(
        inputText = "Kotlin 扩展函数",
        outputText = "Flutter 的列表组件",
        query = vec(0.95f, 0.3122498999f, 0f),
        subQuery = vec(0.05f, 0.9987492177f, 0f),
        prevInput = null,
        tags = listOf(kotlin, flutter),
    )
    check("归入主标签 Kotlin", p3.main is TagDecision.Assign, p3.main.toString())
    eq("归入主标签 id", "kotlin", (p3.main as? TagDecision.Assign)?.tagId)
    check("副候选关联到 Flutter 标签", p3.sub is SubDecision.Link, p3.sub.toString())
    eq("副候选关联目标", "flutter", (p3.sub as? SubDecision.Link)?.tagId)

    // 主标签归入 Kotlin、副候选也贴近 Kotlin：并入主话题，不自关联
    val p4 = Tagger.plan(
        inputText = "Kotlin 扩展函数",
        outputText = "Kotlin 的空安全",
        query = vec(0.95f, 0.3122498999f, 0f),
        subQuery = vec(1f, 0f, 0f),
        prevInput = null,
        tags = listOf(kotlin, flutter),
    )
    eq("副候选贴近主标签并入主话题", SubDecision.None, p4.sub)

    // 无上一轮输入：不算突变
    val p5 = Tagger.plan(
        inputText = "Kotlin 扩展函数",
        outputText = "",
        query = vec(0.95f, 0.3122498999f, 0f),
        subQuery = null,
        prevInput = null,
        tags = listOf(kotlin),
    )
    eq("首轮不突变", false, p5.mutated)

    // 主候选提不出 → 跳过；副候选单独存在也不产生主标签
    val p6 = Tagger.plan(
        inputText = "嗯嗯",
        outputText = "Rust 的所有权",
        query = vec(0.95f, 0.3122498999f, 0f),
        subQuery = vec(0.2f, 0.9797958971f, 0f),
        prevInput = null,
        tags = listOf(kotlin, flutter),
    )
    check("主候选提不出 → 跳过", p6.main is TagDecision.Skip, p6.main.toString())
    eq("主候选跳过原因", "no_info", (p6.main as? TagDecision.Skip)?.reason)
    eq("主跳过则副标签不关联", SubDecision.None, p6.sub)

    // 字面包含补丁：抽出「协程代码」，已有「Kotlin 协程」→ 向量再低也强制归入
    val coroutine = TagRecord("coroutine", "Kotlin 协程", null, vec(0f, 0f, 1f))
    val overlap = Tagger.plan(
        inputText = "帮我看看协程的代码",
        outputText = "",
        query = vec(1f, 0f, 0f),
        subQuery = null,
        prevInput = null,
        tags = listOf(coroutine),
    )
    check("包含关系强制归入", overlap.main is TagDecision.Assign, overlap.main.toString())
    eq("包含归入的 id", "coroutine", (overlap.main as? TagDecision.Assign)?.tagId)

    // 提取器注入：换掉正则实现，plan 用注入的那个
    val fake = object : TagNameExtractor {
        override fun extract(text: String): String? = "注入的标签"
        override fun fallbackName(text: String, minLength: Int): String? = null
    }
    val injected = Tagger.plan(
        inputText = "随便一句话",
        outputText = "",
        query = vec(0f, 0f, 1f),
        subQuery = null,
        prevInput = null,
        tags = emptyList(),
        extractor = fake,
    )
    eq("注入的提取器生效", "注入的标签", (injected.main as? TagDecision.Create)?.name)

    // 短名共享 2 字公共子串不算包含：「话题二」「话题三」是不同话题（向量正交，只有包含能合并）
    val shortNames = Tagger.plan(
        inputText = "话题二",
        outputText = "回答二",
        query = vec(1f, 0f, 0f),
        subQuery = null,
        prevInput = null,
        tags = listOf(tag("t3", 0f, 1f, 0f).copy(name = "话题三")),
    )
    check("短名共享子串不合并", shortNames.main is TagDecision.Create, shortNames.main.toString())
}
