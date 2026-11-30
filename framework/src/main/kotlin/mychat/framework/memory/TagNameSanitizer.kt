package mychat.framework.memory

/**
 * 标签名清洗：防御性两级漏斗的第一级（纯代码规则，绝对不碰模型）。
 *
 * 真机日志暴露的问题：Tagger 直接拿整句当标签名，标签库迅速膨胀。
 * 第一级按优先级提取实体：英文/代码词 → 特定句式主语 → 去语气词后的残余核心；
 * 提取不出才交给第二级（[BehaviorDistiller] 模型蒸馏），再不行走首句截断兜底。
 */
object TagNameSanitizer {

    /** 标签名上限：手机一行读完，超了截到 [MAX_LENGTH] 字并加省略号。 */
    const val MAX_LENGTH = 15

    /** 兜底：首句截断取前多少字。 */
    const val FALLBACK_LIMIT = 10

    /** 英文/代码词：Kotlin、v2.0、Node.js 这类实体，最高优先级。 */
    private val CODE_WORDS = Regex("[A-Za-z][A-Za-z0-9_+#.-]*")

    /** 特定句式主语：我叫xxx / 我是xxx / 使用xxx（截到标点或句尾）。 */
    private val SUBJECT_PATTERNS = listOf(
        Regex("我叫(.+?)(?:[，。,.!！]|$)"),
        Regex("我是(.+?)(?:[，。,.!！]|$)"),
        Regex("使用(.+?)(?:[，。,.!！]|$)"),
    )

    /** 标点统一成空格。 */
    private val PUNCTUATION = Regex("[，。！？、；：,!?;:…]+")

    /** 虚词/代词/常见动词：逐个字符去掉，只留名词与实体。 */
    private val FILLER_CHARS =
        "我你您他她它们叫特 别喜欢这那哪哪个么呢吧啊哦呃咦呜吁哈嗯呀喂噢诶喔把被给让用写做要看会能想要去来对跟和就都还也很太最更没没有什么怎么为什么因为所以但是然后其实现在一点一下一些是的了着帮"

    /** 整句语气词：全是这些字时没有话题，不建标签。 */
    private val INTERJECTION_CHARS = "啊哦呃咦呜吁嗯哈呀喂噢诶喔"

    /**
     * 第一级规则提取；提取不出明确实体返回 null（由调用方走第二级/兜底）。
     */
    fun extract(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        // 1. 英文/代码词优先：明确的实体直接用，不去请求管家
        val codeWords = CODE_WORDS.findAll(trimmed).map { it.value }.distinct()
        if (codeWords.any()) return codeWords.joinToString(" ")
        // 2. 特定句式的主语
        SUBJECT_PATTERNS.firstNotNullOfOrNull { it.find(trimmed) }
            ?.groupValues?.get(1)?.trim()
            ?.takeIf { it.length >= MIN_CORE_LENGTH }
            ?.let { return it }
        // 3. 去语气词/虚词后的残余核心
        val core = junkOut(trimmed)
        if (core.length >= MIN_CORE_LENGTH) return core
        return null
    }

    /** 规则清洗整句（extract 的截断封装）。 */
    fun sanitize(text: String): String? = extract(text)?.let { fit(it) }

    /** 首句截断兜底：前 10 字去标点与语气词；提不出内容返回 null。 */
    fun fallback(text: String): String? {
        val core = junkOut(text.trim().take(FALLBACK_LIMIT))
        return core.takeIf { it.isNotBlank() && it.length >= MIN_CORE_LENGTH }
    }

    /** 截断到 [MAX_LENGTH] 字：超长时留 14 字加省略号，总长仍不超上限。 */
    fun fit(name: String): String =
        if (name.length <= MAX_LENGTH) name else name.take(MAX_LENGTH - 1) + "…"

    private fun junkOut(s: String): String =
        s.map { if (it in FILLER_CHARS || it in INTERJECTION_CHARS) ' ' else it }
            .joinToString("")
            .replace(PUNCTUATION, " ")
            .replace(Regex(" {2,}"), " ")
            .trim()

    private const val MIN_CORE_LENGTH = 2
}
