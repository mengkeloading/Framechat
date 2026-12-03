package mychat.framework.memory

// [SKELETON]

/**
 * 打标门禁：意图来源 + 实体名词命中器。
 *
 * 闲聊门禁（路线一）需要两个「外部」事实：这一轮是不是闲聊、句子里有没有
 * 英文/生活实体。两者都不该由提取规则自己猜 —— 意图来自管家分类，实体命中
 * 是独立策略，所以做成接口注入宿主侧打标服务（换分类器或换实体表都
 * 不用动打标判定）。
 *
 * 积木法则：接口即插槽；真实实现在宿主侧装配（App.kt）。
 */

/** 意图来源：判断「这一轮是不是闲聊」。实现要 fail-open（抛异常/返回 null 都当未知）。 */
interface IntentProvider {
    suspend fun intentOf(text: String): String?
}

/** 英文/代码词命中器：闲聊里唯一值得建标签的例外通道之一。 */
interface ProperNounMatcher {
    fun findEnglishTechTerms(text: String): List<String>
}

/** 正则实现：沿用提取器同款的英文/代码词规则。 */
object RegexProperNounMatcher : ProperNounMatcher {
    private val CODE_WORDS = Regex("[A-Za-z][A-Za-z0-9_+#.-]*")

    override fun findEnglishTechTerms(text: String): List<String> =
        CODE_WORDS.findAll(text).map { it.value }.toList().distinct()
}

/** 生活实体：闲聊里另一类值得建标签的话题（天气/旅游/…）。 */
val LIFE_ENTITIES = setOf("天气", "旅游", "美食", "电影", "音乐", "运动")

/** 闲聊门禁的例外命中：英文技术词 + 生活实体；空 = 纯寒暄，不值得打标。 */
fun properNounHits(
    text: String,
    matcher: ProperNounMatcher = RegexProperNounMatcher,
): List<String> = buildList {
    addAll(matcher.findEnglishTechTerms(text))
    LIFE_ENTITIES.forEach { if (text.contains(it)) add(it) }
}.distinct()
