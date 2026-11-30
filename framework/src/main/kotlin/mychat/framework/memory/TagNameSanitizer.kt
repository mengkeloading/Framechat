package mychat.framework.memory

/**
 * 标签名清洗：把用户整句提炼成短标签名。
 *
 * 真机日志暴露的问题：Tagger 直接拿整句当标签名（"我叫张三，我特别喜欢用 Kotlin 写"），
 * 标签库迅速膨胀且毫无复用性。这里用停用词表做零成本清洗，不上 NLP：
 * 去掉引导词与虚词，保留名词/实体；整句都是语气词时返回 null，由调用方 Skip。
 */
object TagNameSanitizer {

    /** 标签名上限：手机一行读完，超了截到 [MAX_LENGTH] 字并加省略号。 */
    const val MAX_LENGTH = 15

    /** 兜底：提取不出名词时取原句前多少字。 */
    const val FALLBACK_LIMIT = 10

    /** 引导词/废话前缀，按长词优先去掉。 */
    private val PREFIX_WORDS =
        listOf(
            "我特别喜欢", "特别喜欢", "请问一下", "能不能帮我", "请帮我", "麻烦帮我",
            "我想问一下", "我想问", "请问", "能不能", "可以帮我", "帮我", "麻烦",
            "我叫", "我在", "我想", "我爱", "我喜欢", "请", "帮我", "你", "我",
        )

    /** 虚词/代词/常见动词：逐个字符去掉，只留名词与实体。 */
    private val FILLER_CHARS =
        "我你您他她它们叫特 别喜欢这那哪哪个么呢吧啊哦呃咦呜吁哈嗯呀喂噢诶喔把被给让用写做要看会能想要去来对跟和就都还也很太最更没没有什么怎么为什么因为所以但是然后其实现在一点一下一些是的了着"

    /** 整句语气词：全是这些字时没有话题，不建标签。 */
    private val INTERJECTION_CHARS = "啊哦呃咦呜吁嗯哈呀喂噢诶喔"

    /** 标点统一成空格，避免"张三，Kotlin"黏在一起。 */
    private val PUNCTUATION = Regex("[，。！？、；：,!?;:]+")

    /**
     * 清洗后的标签名；整句没有可提取内容时返回 null（调用方 Skip "no_info"）。
     */
    fun sanitize(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        var s = trimmed
        while (true) {
            val removed = PREFIX_WORDS.firstOrNull { s.startsWith(it) } ?: break
            s = s.removePrefix(removed).trim()
        }
        val core = s.map { if (it in FILLER_CHARS) ' ' else it }
            .joinToString("")
            .replace(PUNCTUATION, " ")
            .replace(Regex(" {2,}"), " ")
            .trim()
        if (core.isNotEmpty() && core.length >= MIN_CORE_LENGTH) return fit(core)
        // 提取不出名词：整句都是语气词 → null；否则兜底取原句前 10 字
        if (trimmed.all { it in INTERJECTION_CHARS }) return null
        val fallback = trimmed.take(FALLBACK_LIMIT).trim()
        return fallback.ifBlank { null }
    }

    /** 截断到 [MAX_LENGTH] 字：超长时留 14 字加省略号，总长仍不超上限。 */
    fun fit(name: String): String =
        if (name.length <= MAX_LENGTH) name else name.take(MAX_LENGTH - 1) + "…"

    private const val MIN_CORE_LENGTH = 2
}
