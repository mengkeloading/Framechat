package mychat.framework.memory

/**
 * 标签名提取：纯规则、确定性、单级 —— 全程不碰模型。
 *
 * 按优先级收集实体：英文/代码词 → 特定句式主语 → 去虚词后的残余核心 → 首句截断兜底。
 * 整句全是语气词时没有话题，返回空。
 */
object TagNameSanitizer {

    /** 标签名上限：手机一行读完，超了截到 [MAX_LENGTH] 字并加省略号。 */
    const val MAX_LENGTH = 15

    /** 兜底：首句截断取前多少字（8-12 区间取中）。 */
    const val FALLBACK_LIMIT = 10

    /** 英文/代码词：Kotlin、v2.0、Node.js 这类实体，最高优先级。 */
    private val CODE_WORDS = Regex("[A-Za-z][A-Za-z0-9_+#.-]*")

    /** 特定句式主语：我叫/我是/叫我/使用 后面 2-4 个中文字（截到标点或句尾）。 */
    private val SUBJECT_PATTERNS = listOf(
        Regex("我叫([\\u4e00-\\u9fa5]{2,4})(?:[，。,.!！]|$)"),
        Regex("我是([\\u4e00-\\u9fa5]{2,4})(?:[，。,.!！]|$)"),
        Regex("叫我([\\u4e00-\\u9fa5]{2,4})(?:[，。,.!！]|$)"),
        Regex("使用([\\u4e00-\\u9fa5]{2,4})(?:[，。,.!！]|$)"),
    )

    /** 标点统一成空格。 */
    private val PUNCTUATION = Regex("[，。！？、；：,!?;:…]+")

    /** 虚词/代词/常见动词：逐个字符去掉，只留名词与实体。 */
    private val FILLER_CHARS =
        "我你您他她它们叫特别喜欢这那哪个么呢吧啊哦呃咦呜吁哈嗯呀喂噢诶喔把被给让用写做要看会能想要去来对跟和就都还也很太最更没没有什么怎么为什么因为所以但是然后其实现在一点一下一些是的了着帮"

    /**
     * 时间词：整句命中 → 本轮是「查旧记忆」任务（由 TimeWords 强制穿透检索），
     * 绝不拿时间词新建标签。
     */
    private val TIME_WORDS = Regex(
        "刚才|刚刚|最近|上次|之前|前面|上一次|昨天|前天|上周|上个月|上月|前年|半年前|" +
            "三个月前|一个月前|一年前|前些时候|以前|前两天|前几天",
    )

    /**
     * 疑问/虚词黑名单：候选名里含这些词直接 Skip —— 它们不是话题，
     * 是提问的方式（「聊」「啥」「什么」「怎么」）。
     */
    private val NOISE_WORDS = Regex("聊|聊过|啥|嘛|呗|咋|咋样|为什么|为何|谁|哪|哪里|什么|怎么")

    /**
     * 动宾前缀：提取前强制截掉，只留名词（「帮我讲个故事」→「故事」）。
     *
     * 长前缀优先（「请问」先于「请」），循环截到不再变化 —— 「我想能否写一段」
     * 这类叠句要逐层剥干净。剥离只发生在句首：句中的动词是话题的一部分。
     */
    private val VERB_PREFIXES = listOf(
        "帮我", "给我", "讲个", "写一段", "查一下", "请问", "怎么做", "为什么",
        "我想", "能否", "可以", "麻烦", "请", "来一个", "来个",
    )

    private val VERB_PREFIXES_LONGEST_FIRST = VERB_PREFIXES.sortedByDescending { it.length }

    /** 整句语气词：全是这些字时没有话题，不提取。 */
    private val INTERJECTION_CHARS = "啊哦呃咦呜吁嗯哈呀喂噢诶喔"

    /**
     * 全部规则命中的实体（按优先级、去重）；整句全是语气词时为空。
     *
     * 结构化规则（英文词、句式主语）命中后不再走残余核心 —— 那会把
     * 已明确的实体重新搅成一句长文本。
     */
    fun extractAll(text: String): List<String> {
        val trimmed = stripVerbPrefixes(text)
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed.all { it in INTERJECTION_CHARS }) return emptyList()
        if (TIME_WORDS.containsMatchIn(trimmed)) return emptyList()
        val names = buildList {
            addAll(CODE_WORDS.findAll(trimmed).map { it.value }.distinct())
            addAll(
                SUBJECT_PATTERNS.flatMap { it.findAll(trimmed) }
                    .map { it.groupValues[1] }.distinct()
            )
        }
        if (names.isNotEmpty()) return names
        val core = junkOut(trimmed)
        if (core.length >= MIN_CORE_LENGTH && !NOISE_WORDS.containsMatchIn(core)) {
            return listOf(core)
        }
        val fallback = junkOut(trimmed.take(FALLBACK_LIMIT))
        return fallback.takeIf {
            it.length >= MIN_CORE_LENGTH && !NOISE_WORDS.containsMatchIn(it)
        }?.let { listOf(it) } ?: emptyList()
    }

    /** 标签名：多实体时取优先级最高的那个；提不出返回 null。 */
    fun extract(text: String): String? = extractAll(text).firstOrNull()?.let { fit(it) }

    /**
     * 兜底名：规则一条都没命中时用去虚词后的核心建名，保证这一轮不至于彻底失忆。
     *
     * 只该在 extract 返回 null 且输入够长时使用 —— 纯语气词句不值得建标签。
     */
    fun fallbackName(text: String, minLength: Int = 6): String? {
        val trimmed = stripVerbPrefixes(text)
        if (trimmed.length < minLength) return null
        if (TIME_WORDS.containsMatchIn(trimmed)) return null
        val core = junkOut(trimmed.take(FALLBACK_LIMIT))
        return core.takeIf {
            it.length >= MIN_CORE_LENGTH && !NOISE_WORDS.containsMatchIn(it)
        }?.let { fit(it) }
    }

    /** 截断到 [MAX_LENGTH] 字：超长时留 14 字加省略号，总长仍不超上限。 */
    fun fit(name: String): String =
        if (name.length <= MAX_LENGTH) name else name.take(MAX_LENGTH - 1) + "…"

    private fun stripVerbPrefixes(text: String): String {
        var working = text.trim()
        var changed = true
        while (changed) {
            changed = false
            for (p in VERB_PREFIXES_LONGEST_FIRST) {
                if (working.startsWith(p)) {
                    working = working.removePrefix(p).trim()
                    changed = true
                }
            }
        }
        return working
    }

    private fun junkOut(s: String): String =
        s.map { if (it in FILLER_CHARS || it in INTERJECTION_CHARS) ' ' else it }
            .joinToString("")
            .replace(PUNCTUATION, " ")
            .replace(Regex(" {2,}"), " ")
            .trim()

    private const val MIN_CORE_LENGTH = 2
}
