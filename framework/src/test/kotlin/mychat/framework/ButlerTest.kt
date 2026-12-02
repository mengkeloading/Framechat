package mychat.framework

import mychat.framework.butler.Butler
import mychat.framework.butler.ButlerRouterManager
import mychat.framework.butler.DualModelRouter
import mychat.framework.butler.LocalVectorRouter
import mychat.framework.butler.NoneRouter
import mychat.framework.butler.OnlineSkillSelector
import mychat.framework.butler.RegexRouter
import mychat.framework.butler.SingleModelRouter
import mychat.framework.butler.ButlerManager
import mychat.framework.butler.Intent
import mychat.framework.butler.KeywordButler
import mychat.framework.butler.NoButler
import mychat.framework.butler.PromptByIntent
import mychat.framework.butler.ModuleMeta
import mychat.framework.butler.RouteResult
import mychat.framework.butler.SemanticButler
import mychat.framework.embedding.Candidate
import mychat.framework.embedding.ModuleRouter
import mychat.framework.embedding.ModuleSelector
import mychat.framework.embedding.TextEmbedder
import mychat.framework.hook.ModuleManifest
import mychat.framework.hook.ModulePackage
import kotlin.system.exitProcess
import kotlinx.coroutines.runBlocking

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

private class MapEmbedder(
    private val table: Map<String, FloatArray>,
    override val ready: Boolean = true,
) : TextEmbedder {
    var queryCalls = 0
        private set

    /** 先精确匹配，再退到「包含」——模块文档文本是拼接出来的，不会与 key 完全相等。 */
    override fun embed(text: String): FloatArray? {
        table[text]?.let { return it }
        return table.entries
            .filter { text.contains(it.key) }
            .maxByOrNull { it.key.length }
            ?.value
    }

    override fun embedQuery(text: String): FloatArray? {
        queryCalls++
        return embed(text)
    }

    override fun embedPassage(text: String): FloatArray? = embed(text)
}

fun main() {
    semanticTests()
    intentTests()
    notReadyTests()
    keywordTests()
    noButlerTests()
    managerTests()
    routerTests()

    println()
    println("PASS $passed / ${passed + failures.size}")
    if (failures.isNotEmpty()) {
        failures.forEach { println("  - $it") }
        exitProcess(1)
    }
}

// ---------- 语义管家：与 ModuleRouter 结果一致 ----------

private fun semanticTests() {
    val embedder = MapEmbedder(
        mapOf(
            "q_story" to floatArrayOf(1f, 0f),
            "doc_novel" to floatArrayOf(1f, 0f),
            "doc_calc" to floatArrayOf(0f, 1f),
            "q_none" to floatArrayOf(-1f, -1f),
        )
    )
    val butler = SemanticButler(embedder)
    val metas = listOf(
        ModuleMeta("skill_novel", "小说写作", "", null, "doc_novel"),
        ModuleMeta("local_calc", "本地计算", "", null, "doc_calc"),
    )
    val candidates = listOf(
        Candidate("skill_novel", floatArrayOf(1f, 0f)),
        Candidate("local_calc", floatArrayOf(0f, 1f)),
    )

    // 等价性：管家结果必须与直接调 ModuleRouter.decide 完全一致
    for (query in listOf("q_story", "q_none")) {
        val q = embedder.embedQuery(query)!!
        val expected = ModuleRouter.decide(q, candidates).modules
        val actual = butler.route(query, metas).modules
        eq("butler: $query 与 ModuleRouter 一致", expected, actual)
    }

    val story = butler.route("q_story", metas)
    eq("butler: 命中小说", listOf("skill_novel"), story.modules)
    eq("butler: reason=hit", "hit", story.reason)
    check("butler: scores 带分数", story.scores.containsKey("skill_novel"))

    val none = butler.route("q_none", metas)
    eq("butler: 全低返回空", emptyList<String>(), none.modules)

    eq("butler: 未知查询拿不到向量", "no_vector", butler.route("ghost", metas).reason)
    eq("butler: 空模块直接 empty", "empty", butler.route("q_story", emptyList()).reason)

    // classify 现在先走关键词规则；判不出特征词时给 chat（最保守的假设）
    eq("butler: classify 关键词兜底为 chat", "chat", butler.classify("x"))
    eq("butler: normalize 未实现", null, butler.normalize("x"))
    eq("butler: judge 未实现", null, butler.judge("x", "y"))
}

// ---------- 类型判定 ----------

private fun intentTests() {
    val keyword = KeywordButler()

    eq("intent: 算一下 12*37", "calc", keyword.classify("算一下 12*37"))
    eq("intent: 代码有问题吗", "code", keyword.classify("这段代码有问题吗"))
    eq("intent: 帮我写个故事", "writing", keyword.classify("帮我写个故事"))
    eq("intent: 什么是协程", "question", keyword.classify("什么是协程"))
    eq("intent: 今天天气怎么样", "chat", keyword.classify("今天天气怎么样"))

    // 技术词优先：同时含「写」和 Java 时判 CODE
    eq(
        "intent: Java 示例判 CODE",
        "code",
        keyword.classify("帮我写个 Java 的 hello world")
    )
    eq("intent: 写一段代码判 CODE", "code", keyword.classify("写一段代码"))

    // skill_novel 的示例不能和代码类共享前缀
    run {
        val file = java.io.File(
            "../android/app/src/main/assets/modules/skill-novel/MODULE.md"
        )
        check("novel: 模块文件存在", file.exists(), file.absolutePath)
        if (file.exists()) {
            val text = file.readText()
            check(
                "novel: 示例不以「帮我写个」开头",
                !text.contains("\"帮我写个"),
                text.lines().filter { it.trimStart().startsWith("- ") }.toString()
            )
            check("novel: 示例含讲个故事", text.contains("给我讲个故事"))
        }
    }

    // 类型片段：五种都有，未知不给
    check("intent: 五种片段齐全", Intent.entries.all { PromptByIntent.textOf(it.id) != null })
    eq("intent: 未知类型不给片段", null, PromptByIntent.textOf("lua"))
    eq("intent: 无管家不判断", null, NoButler().classify("这段代码有问题吗"))
}

// ---------- 模型未就绪 ----------

private fun notReadyTests() {
    val embedder = MapEmbedder(
        mapOf("q" to floatArrayOf(1f, 0f), "小说写作" to floatArrayOf(1f, 0f)),
        ready = false
    )
    val butler = SemanticButler(embedder)
    val metas = listOf(ModuleMeta("skill_novel", "小说写作", "", null, "小说写作"))

    val route = butler.route("q", metas)
    eq("ready: 未就绪时返回空", emptyList<String>(), route.modules)
    eq("ready: reason=not_ready", "not_ready", route.reason)
    eq("ready: 未就绪时不调 embedQuery", 0, embedder.queryCalls)

    val modules = listOf(
        ModulePackage(
            manifest = ModuleManifest("skill_novel", "小说写作", description = "写故事"),
            body = "", scripts = emptyMap(), references = mapOf("SKILL.md" to "规范")
        )
    )
    // 模型没就绪 ≠ 兜底注入：没算出向量就是没命中
    eq(
        "ready: 未就绪时不注入",
        emptySet<String>(),
        ModuleSelector.select(modules, route)
    )
}

// ---------- 关键词管家 ----------

private fun keywordTests() {
    val butler = KeywordButler()
    val metas = listOf(
        ModuleMeta(
            "skill_novel", "小说写作",
            "小说写作。用户说\"帮我写个故事\"\"写一段描写\"时使用。",
            prefix = "小说"
        ),
        ModuleMeta("local_calc", "本地计算", "本地计算。用户说\"算一下\"\"等于多少\"时使用。")
    )

    eq("keyword: 描述里的说法命中", listOf("skill_novel"), butler.route("帮我写个故事", metas).modules)
    eq("keyword: 前缀也能命中", listOf("skill_novel"), butler.route("小说：写一段雨夜", metas).modules)
    eq("keyword: 未命中返回空", emptyList<String>(), butler.route("今天天气不错", metas).modules)
    eq("keyword: 空查询返回空", emptyList<String>(), butler.route("  ", metas).modules)
    check(
        "keyword: 关键词包含前缀与引号片段",
        butler.keywordsOf(metas[0]).contains("小说") &&
            butler.keywordsOf(metas[0]).contains("帮我写个故事")
    )
    eq("keyword: similarity 没有模型时为 0", 0f, butler.similarity("a", "b"))
}

// ---------- 无管家 ----------

private fun noButlerTests() {
    val butler = NoButler()
    val metas = listOf(ModuleMeta("a", "a", "描述"))
    val result = butler.route("随便", metas)
    eq("none: 永远返回空", emptyList<String>(), result.modules)
    eq("none: reason=no_butler", "no_butler", result.reason)
    eq("none: similarity 为 0", 0f, butler.similarity("a", "b"))
}

// ---------- 管理器：切换与 fail-open ----------

private fun managerTests() {
    val embedder = MapEmbedder(
        mapOf(
            "q" to floatArrayOf(1f, 0f),
            "帮我写个故事" to floatArrayOf(1f, 0f),
            "小说写作" to floatArrayOf(1f, 0f),
        )
    )
    val manager = ButlerManager(
        mapOf(
            SemanticButler.ID to { SemanticButler(embedder) },
            KeywordButler.ID to { KeywordButler() },
            NoButler.ID to { NoButler() },
            "boom" to { BoomButler() },
        )
    )

    val novel = ModulePackage(
        manifest = ModuleManifest(
            id = "skill_novel", name = "小说写作",
            description = "小说写作。用户说\"帮我写个故事\"时使用。",
            prefix = "小说"
        ),
        body = "", scripts = emptyMap(), references = mapOf("SKILL.md" to "规范")
    )
    val modules = listOf(novel)

    eq("manager: semantic 命中", listOf("skill_novel"), manager.route("semantic", "帮我写个故事", modules).modules)
    eq("manager: keyword 也命中", listOf("skill_novel"), manager.route("keyword", "帮我写个故事", modules).modules)
    eq("manager: none 返回空", emptyList<String>(), manager.route("none", "帮我写个故事", modules).modules)
    eq("manager: 未知 id 回落到默认", listOf("skill_novel"), manager.route("ghost", "帮我写个故事", modules).modules)

    // fail-open：管家抛异常 → 空结果 + reason=error → 不注入模块规范
    val broken = manager.route("boom", "帮我写个故事", modules)
    eq("manager: 异常时返回空", emptyList<String>(), broken.modules)
    eq("manager: 异常时 reason=error", "error", broken.reason)
    eq(
        "manager: 异常后不注入",
        emptySet<String>(),
        ModuleSelector.select(modules, broken)
    )

    // 切换后行为随之变化
    val asSemantic = manager.route("semantic", "帮我写个故事", modules)
    val asNone = manager.route("none", "帮我写个故事", modules)
    check("manager: 切换后结果不同", asSemantic.modules != asNone.modules)
}

private class BoomButler : Butler {
    override val id: String = "boom"
    override val name: String = "会抛异常"
    override fun route(query: String, modules: List<ModuleMeta>): RouteResult =
        throw IllegalStateException("boom")
    override fun classify(text: String): String? = null
    override fun normalize(text: String): String? = null
    override fun judge(output: String, spec: String) = null
    override fun similarity(a: String, b: String): Float = 0f
}

// ---------- 技能路由：四模式 + 管理器 ----------

private fun routerTests() = kotlinx.coroutines.runBlocking {
    val metas = listOf(
        ModuleMeta(
            "skill_novel", "小说写作",
            "小说写作。用户说\"帮我写个故事\"时使用。",
            prefix = "小说",
        ),
        ModuleMeta("local_calc", "本地计算", "本地计算。用户说\"算一下\"时使用。"),
    )

    // 极速：关键词命中 / 未命中 / 空查询
    val regex = RegexRouter()
    eq("router: regex 命中", listOf("skill_novel"), regex.route("帮我写个故事", metas).modules)
    eq("router: regex 未命中", emptyList<String>(), regex.route("今天天气不错", metas).modules)
    eq("router: regex 空查询", "empty", regex.route("  ", metas).reason)
    eq("router: regex 空模块", "empty", regex.route("x", emptyList()).reason)

    // 智能：向量平移等价性（与 ModuleRouter 一致）
    val embedder = MapEmbedder(
        mapOf(
            "帮我写个故事" to floatArrayOf(1f, 0f),
            "小说写作" to floatArrayOf(1f, 0f),
            "算一下" to floatArrayOf(0f, 1f),
            "本地计算" to floatArrayOf(0f, 1f),
        )
    )
    val smart = LocalVectorRouter(embedder)
    eq("router: smart 命中小说", listOf("skill_novel"), smart.route("帮我写个故事", metas).modules)
    eq("router: smart 命中计算", listOf("local_calc"), smart.route("算一下", metas).modules)
    eq("router: smart 未知查询 no_vector", "no_vector", smart.route("x", metas).reason)
    eq("router: smart 空模块", "empty", smart.route("x", emptyList()).reason)

    // 单核 / 双核：selector 正常 → 透传；失败 → fail-open
    val good = object : OnlineSkillSelector {
        override suspend fun select(query: String, modules: List<ModuleMeta>): RouteResult? =
            RouteResult(listOf("skill_novel"), "hit")
    }
    val single = SingleModelRouter(good)
    val dual = DualModelRouter(good)
    eq("router: single 透传", listOf("skill_novel"), single.route("帮我写个故事", metas).modules)
    eq("router: dual 透传", listOf("skill_novel"), dual.route("帮我写个故事", metas).modules)
    eq("router: single 空模块", "empty", single.route("x", emptyList()).reason)

    val dead = object : OnlineSkillSelector {
        override suspend fun select(query: String, modules: List<ModuleMeta>): RouteResult? = null
    }
    eq("router: single 失败 fail-open", emptyList<String>(), SingleModelRouter(dead).route("x", metas).modules)
    eq("router: single 失败 reason", "online_failed", SingleModelRouter(dead).route("x", metas).reason)
    eq("router: dual 失败 fail-open", emptyList<String>(), DualModelRouter(dead).route("x", metas).modules)

    // 不路由
    eq("router: none 不路由", "no_butler", NoneRouter().route("x", metas).reason)

    // 管理器：旧值映射 + 实例化
    val manager = ButlerRouterManager(
        mapOf(
            RegexRouter.ID to { RegexRouter() },
            LocalVectorRouter.ID to { LocalVectorRouter(embedder) },
            SingleModelRouter.ID to { SingleModelRouter(good) },
            DualModelRouter.ID to { DualModelRouter(good) },
            NoneRouter.ID to { NoneRouter() },
        )
    )
    eq("router: 旧 semantic 映射", LocalVectorRouter.ID, manager.normalizeMode("semantic"))
    eq("router: 旧 keyword 映射", RegexRouter.ID, manager.normalizeMode("keyword"))
    eq("router: 旧 none 映射", NoneRouter.ID, manager.normalizeMode("none"))
    eq("router: 未知值原样", "ghost", manager.normalizeMode("ghost"))
    eq("router: null 回落默认", LocalVectorRouter.ID, manager.normalizeMode(null))
    eq("router: 智能实例化命中", listOf("skill_novel"), manager.route("local_vector", "帮我写个故事", metas).modules)
    eq("router: 极速实例化命中", listOf("skill_novel"), manager.route("regex", "帮我写个故事", metas).modules)
    eq("router: 旧值经管理器生效", listOf("skill_novel"), manager.route("semantic", "帮我写个故事", metas).modules)
    eq("router: none 实例化不路由", "no_butler", manager.route("none", "帮我写个故事", metas).reason)
    eq("router: 缓存命中同实例", manager.current("regex"), manager.current("regex"))
}
