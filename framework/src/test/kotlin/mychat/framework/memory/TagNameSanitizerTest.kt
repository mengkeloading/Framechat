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

fun main() {
    mixedEntityTests()
    codeWordTests()
    subjectPatternTests()
    interjectionTests()
    fallbackTests()
    fitTests()
    decideIntegrationTests()
    blacklistTests()
    prefixStripTests()

    if (failures.isEmpty()) {
        println("PASS $passed / $passed")
    } else {
        failures.forEach { f -> println("FAIL  $f") }
        exitProcess(1)
    }
}

/** 一句话里同时有句式主语和英文词：两条规则都要命中。 */
private fun mixedEntityTests() {
    println("== 混合实体")
    val mixed = TagNameSanitizer.extractAll("我叫张三，喜欢用 Kotlin 写代码")
    check("extractAll: 句式主语与英文词都提取", mixed.contains("张三") && mixed.contains("Kotlin"), mixed.toString())
    eq("extractAll: 英文词优先在前", "Kotlin", mixed.first())
    eq("extract: 取优先级最高的", "Kotlin", TagNameSanitizer.extract("我叫张三，喜欢用 Kotlin 写代码"))
}

/** 英文/代码词：连续字母数字组合。 */
private fun codeWordTests() {
    println("== 英文/代码词")
    eq("单词", "Kotlin", TagNameSanitizer.extract("Kotlin"))
    eq("带版本号", "v2.0", TagNameSanitizer.extract("v2.0"))
    eq("带点号", "Node.js", TagNameSanitizer.extract("Node.js"))
    eq("多个词按出现序去重", listOf("API", "SDK"), TagNameSanitizer.extractAll("API 和 SDK 都行"))
    eq("中文里的英文词", "Docker", TagNameSanitizer.extract("我想装 Docker"))
}

/** 特定句式主语：触发词后 2-4 个中文字。 */
private fun subjectPatternTests() {
    println("== 句式主语")
    eq("我叫", "张三", TagNameSanitizer.extract("我叫张三"))
    eq("我是", "李四", TagNameSanitizer.extract("我是李四"))
    eq("叫我", "老王", TagNameSanitizer.extract("叫我老王"))
    eq("使用", "数据库", TagNameSanitizer.extract("使用数据库"))
    eq("主语截到标点", "Kotlin", TagNameSanitizer.extract("我叫张三，喜欢 Kotlin"))
    check("主语截到标点：主语仍被提取", TagNameSanitizer.extractAll("我叫张三，喜欢 Kotlin").contains("张三"))
    eq("主语上限 4 字", "张三李四", TagNameSanitizer.extract("我是张三李四"))
    eq("触发词后跟英文不算主语", "Kotlin", TagNameSanitizer.extract("我是Kotlin开发"))
}

/** 整句全是语气词：没有话题，返回 null。 */
private fun interjectionTests() {
    println("== 语气词")
    eq("啊哦厄", null, TagNameSanitizer.extract("啊哦呃"))
    eq("单语气词", null, TagNameSanitizer.extract("嗯"))
    eq("重复语气词", null, TagNameSanitizer.extract("哈哈"))
    eq("喂喂", null, TagNameSanitizer.extract("喂喂"))
    eq("纯标点", null, TagNameSanitizer.extract("。。。"))
    eq("纯虚词", null, TagNameSanitizer.extract("你好"))
}

/** 兜底：结构化规则全落空时走残余核心/首句截断。 */
private fun fallbackTests() {
    println("== 兜底")
    eq("残余核心", "今天天气 样", TagNameSanitizer.extract("今天天气怎么样"))
    check("兜底不超上限", TagNameSanitizer.extract("今天天气怎么样")!!.length <= TagNameSanitizer.MAX_LENGTH)
    eq("提不出内容", null, TagNameSanitizer.extract("嗯……这个那个怎么说呢"))
}

/** 超长标签名截断到一行。 */
private fun fitTests() {
    println("== 截断")
    eq("超长截到 15 字", 15, TagNameSanitizer.fit("一二三四五六七八九十多余的继续写").length)
    eq("恰好 15 字不动", "一二三四五六七八九十X", TagNameSanitizer.fit("一二三四五六七八九十X"))
    eq("extract 同样截断", "KotlinCoroutin…", TagNameSanitizer.extract("KotlinCoroutinesFlowCollector"))
}

/** 动宾剥离：句首动宾前缀强制截掉，只留名词。 */
private fun prefixStripTests() {
    println("== 动宾剥离")
    eq("帮我讲个故事 → 故事", "故事", TagNameSanitizer.extract("帮我讲个故事"))
    eq("我想写一段代码 → 代码", "代码", TagNameSanitizer.extract("我想写一段代码"))
    eq("帮我查一下 Docker → Docker", "Docker", TagNameSanitizer.extract("帮我查一下 Docker"))
    eq("请问怎么用数据库 → 数据库", "数据库", TagNameSanitizer.extract("请问怎么用数据库"))
    eq("叠句逐层剥净", "代码", TagNameSanitizer.extract("我想能否写一段代码"))
    eq("长前缀优先于短前缀", "数据库", TagNameSanitizer.extract("请问使用数据库"))
    check("句中动宾不剥", TagNameSanitizer.extractAll("我喜欢讲故事").contains("讲故事"))
    eq("剥完为空 → null", null, TagNameSanitizer.extract("帮我"))
}

/** 时间词与疑问词：整句含时间词不建标；候选含疑问词 Skip。 */
private fun blacklistTests() {
    println("== 时间词/疑问词黑名单")
    eq("上个月聊了啥 → null", null, TagNameSanitizer.extract("上个月我跟你聊了啥"))
    eq("兜底也不建时间词标签", null, TagNameSanitizer.fallbackName("上个月我跟你聊了啥", 6))
    eq("昨天怎么样 → null", null, TagNameSanitizer.extract("昨天怎么样"))
    eq("刚才说了啥 → null", null, TagNameSanitizer.extract("刚才说了啥"))
    eq("聊啥呢 → null", null, TagNameSanitizer.extract("聊啥呢"))
    eq("正常话题不受影响", "Kotlin", TagNameSanitizer.extract("我想学 Kotlin"))
}

/** plan 集成：只传原文本；null 直接 Skip。 */
private fun decideIntegrationTests() {
    println("== plan 集成")
    val origin = floatArrayOf(1f, 0f)
    val skip = Tagger.plan("啊哦呃", "", origin, null, null, emptyList()).main
    check("纯语气词 → Skip", skip is TagDecision.Skip, skip.toString())
    val create = Tagger.plan("我叫张三", "", origin, null, null, emptyList()).main
    check("句式主语 → Create", create is TagDecision.Create, create.toString())
    eq("Create 的名字是实体", "张三", (create as TagDecision.Create).name)
    val skipNoInfo = Tagger.plan("谢谢", "", origin, null, null, emptyList()).main
    check("寒暄 → Skip", skipNoInfo is TagDecision.Skip, skipNoInfo.toString())
}
