package mychat.framework.memory

/**
 * 标签记忆：用向量给对话贴标签，下一轮遇到相似话题就把上次的内容捞回来。
 *
 * 零模型成本——只用已有的 embedding，不打标、不生成摘要、不额外请求。
 * 所有判断都是纯函数，App 侧只负责存取向量。
 */
data class TagRecord(
    val id: String,
    val name: String,
    val description: String? = null,
    /** 标签的代表向量（创建时就是那轮输入的查询向量）。 */
    val vector: FloatArray,
    /** 可选摘要；现在没有生成器，恒为 null。 */
    val summary: String? = null,
    val strength: Float = TagStrength.INITIAL,
    val readCount: Int = 0,
    val lastReadAt: Long = 0,
    /** 衰减起点；0 表示"就是现在"，避免新标签一创建就欠几十天。 */
    val lastDecayAt: Long = 0,
    /**
     * 这个标签的摘要里提到过的**别的标签名**。
     *
     * 暂时恒为空：等摘要生成时顺手把提及抽出来（下一批）。
     * 字段先立在这儿，是让 [LayeredRecall] 的第三条路径一次写完，不用回头改签名。
     */
    val mentions: List<String> = emptyList(),
    /** 最近两条原文：摘要滞后时补上这一段（见 [RecentMemory]）。 */
    val recent: List<RecentItem> = emptyList(),
    /** 最后一次归入的时间；用来判断这个标签在本次会话里出现过没有。 */
    val lastSeenAt: Long = 0,
) {
    // FloatArray 的默认 equals 是引用比较，data class 生成的实现会误判
    override fun equals(other: Any?): Boolean =
        this === other || (other is TagRecord && id == other.id && name == other.name)

    override fun hashCode(): Int = id.hashCode() * 31 + name.hashCode()
}

/** 打标决策。 */
sealed interface TagDecision {

    /** 归到已有标签。 */
    data class Assign(val tagId: String, val score: Float) : TagDecision

    /** 新建标签。[reason] 为 "first" 表示标签表本来是空的。 */
    data class Create(val name: String, val score: Float, val reason: String? = null) : TagDecision

    /** 分数落在模糊区间，不贴也不建。 */
    data class Skip(val score: Float, val reason: String) : TagDecision

    /** 标签数到顶，不新建。 */
    data class LimitReached(val score: Float) : TagDecision
}

object Tagger {

    /** 高于它归到已有标签。 */
    /**
     * 归入已有标签的门槛。
     *
     * 和 [Recall.MIN]（0.68）只差 0.03：归入的相近消息，召回时基本也够得着。
     * 归类错了用户看不见，只是这条消息
     * 挂在别的标签下面；召回门槛高才能保证塞进上下文的东西确实相关。
     */
    const val ASSIGN_MIN = 0.65f

    /** 低于它才新建；中间是"说不准"。 */
    const val NEW_MAX = 0.40f

    /** 上限：标签表膨胀会让每轮多算 N 次余弦。 */
    const val MAX_TAGS = 200

    /** 新标签名取输入前多少字。 */
    const val NAME_LIMIT = 20

    /** 超过这个长度的"否定"更可能是在讲别的事，按正常话题处理。 */
    const val NEGATIVE_MAX_LENGTH = 15

    /** 没有信息量的寒暄：给它们建标签只会把目录塞满。 */
    val NO_INFO_WORDS = listOf("你好", "在吗", "谢谢", "好的", "嗯", "哦", "哈", "再见")

    /** 比这还短的输入不可能是一个话题。 */
    const val NO_INFO_MAX_LENGTH = 2

    fun decide(
        query: FloatArray,
        tags: List<TagRecord>,
        text: String,
        assignMin: Float = ASSIGN_MIN,
        newMax: Float = NEW_MAX,
        maxTags: Int = MAX_TAGS,
        distiller: BehaviorDistiller = NoopBehaviorDistiller,
    ): TagDecision {
        // "不对，不是这个"是对上一轮的纠正，不是新话题：短句否定一律不建标签，
        // 否则每纠正一次就多一个叫"不对"的标签。
        if (text.trim().length <= NEGATIVE_MAX_LENGTH && MemoryFeedback.isNegative(text)) {
            return TagDecision.Skip(0f, "negative_statement")
        }

        // 寒暄与超短句：没有话题可言，建出来就是噪音
        val trimmed = text.trim()
        if (trimmed.length <= NO_INFO_MAX_LENGTH || NO_INFO_WORDS.any { trimmed == it }) {
            return TagDecision.Skip(0f, "no_info")
        }

        // 新标签名：先走行为蒸馏（未来接模型），蒸馏不出用规则清洗；整句提不出内容则不建
        val newName = newTagName(text, distiller) ?: return TagDecision.Skip(0f, "no_info")

        // 一个标签都没有：第一轮直接建。不比较、不判模糊 —— 没有可比的东西。
        if (tags.isEmpty()) {
            return TagDecision.Create(newName, 0f, reason = "first")
        }
        val best = tags.maxByOrNull { cosine(query, it.vector) }
            ?: return TagDecision.Create(newName, 0f, reason = "first")
        val score = cosine(query, best.vector)
        if (score >= assignMin) return TagDecision.Assign(best.id, score)
        // 不够像就不能算"属于已有话题"：模糊时建新标签，而不是丢掉这一轮。
        // 丢掉会让"帮我写个故事"这种跟哪个话题都只有 0.46 相似的输入永远进不了记忆。
        if (tags.size >= maxTags) return TagDecision.LimitReached(score)
        if (score >= newMax) {
            return TagDecision.Create(newName, score, reason = "ambiguous_new")
        }
        return TagDecision.Create(newName, score)
    }

    /**
     * 新建标签名的防御性两级漏斗：
     * 第一级纯代码规则（[TagNameSanitizer.extract]，永远先走、不碰模型）；
     * 第二级模型行为蒸馏（[BehaviorDistiller]，仅第一级空手而归时）；
     * 蒸馏失败/超时/格式错误 → 首句截断兜底。全部落空返回 null，调用方 Skip。
     */
    private fun newTagName(text: String, distiller: BehaviorDistiller): String? {
        val baseName = TagNameSanitizer.extract(text)
        if (baseName != null) return TagNameSanitizer.fit(baseName)
        val distilled = distiller.distill(text)
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }
            ?.joinToString(" ")
            ?.takeIf { it.isNotBlank() }
        if (distilled != null) return TagNameSanitizer.fit(distilled)
        return TagNameSanitizer.fallback(text)
    }

    fun nameOf(text: String): String {
        val trimmed = text.trim().replace('\n', ' ')
        return if (trimmed.length <= NAME_LIMIT) trimmed else trimmed.take(NAME_LIMIT)
    }

    private fun cosine(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        var na = 0f
        var nb = 0f
        val n = minOf(a.size, b.size)
        for (i in 0 until n) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        if (na == 0f || nb == 0f) return 0f
        return dot / (kotlin.math.sqrt(na) * kotlin.math.sqrt(nb))
    }
}

/**
 * 回忆素材：只取用户说过的话。
 *
 * 为什么不取模型回答：回答是"当时的解释"，换个说法就过时；用户的提问才是
 * 这个话题的稳定事实。而且回答里带结论，注入回去容易让模型照抄旧结论。
 */
data class MemoryItem(val role: String, val text: String)

/** 命中的回忆。 */
data class RecallHit(
    val tagId: String,
    val tagName: String,
    val score: Float,
    val text: String,
    /** name_only / summary / full */
    val depth: String = "summary",
    /** 这次用的摘要；null = 走的是原话 */
    val summary: String? = null,
    /** 原话兜底（该标签下最近的用户消息），始终算好，供调用方切换 */
    val fallbackText: String = "",
)

object Recall {

    /**
     * 低于它不注入。
     *
     * 0.55 太松——BGE 短中文里"沾边"轻松就能过 0.55，结果是模型被无关旧内容带偏。
     * 真实相关的同话题句子一般在 0.65~0.8，所以门槛定在 0.68：
     * **宁可少注入，不可错注入。**
     *
     * ⚠️ 与 [Tagger.ASSIGN_MIN]（0.55）之间是刻意留的空档：0.55~0.68 的消息
     * 会归入已有标签，但下一次不会被召回。归入对用户无感（只是归类），
     * 召回却要把内容塞进模型上下文，错召回比漏召回伤得多。
     * 别为了"归入就能召回"把这里降到 0.55。
     */
    const val MIN = 0.68f

    /**
     * 强度闸门：低于它不主动召回（但标签仍可见）。
     *
     * 与归档阈值分开：归档是"再也不提"，闸门是"这次先不提" —— 强度还能靠召回涨回来。
     */
    const val MIN_STRENGTH = 0.22f

    /**
     * @param summaryOf 标签摘要；现在没有生成器，恒为 null
     * @param recentOf  该标签下最近的原文（已按时间倒序）
     */
    fun select(
        query: FloatArray,
        tags: List<TagRecord>,
        summaryOf: (String) -> String?,
        recentOf: (String) -> List<MemoryItem>,
        min: Float = MIN,
        maxMessages: Int = 2,
        excerpt: Int = 200,
        now: Long = System.currentTimeMillis(),
    ): RecallHit? {
        if (tags.isEmpty()) return null

        // 归档的不参与召回；其余按「余弦 × 强度加权」排序
        val scored = tags.mapNotNull { tag ->
            val strength = TagStrength.current(tag, now)
            val depth = TagStrength.depthOf(strength)
            if (depth == DEPTH_ARCHIVED) return@mapNotNull null
            if (strength < MIN_STRENGTH) return@mapNotNull null
            val cosine = cosine(query, tag.vector)
            Scored(tag, cosine * TagStrength.weight(strength), cosine, depth)
        }
        val best = scored.maxByOrNull { it.finalScore } ?: return null
        if (best.cosine < min) return null

        val userLines = recentOf(best.tag.id).filter { it.role.equals("user", ignoreCase = true) }
        // full 层多给几条：摘要缺失时靠原话撑起上下文
        val fallbackText = userLines
            .take(if (best.depth == DEPTH_FULL) FULL_MESSAGES else maxMessages)
            .map { it.text.take(excerpt) }
            .joinToString("\n---\n")

        // 摘要优先：标签自带的那份（压缩链路落库）→ 调用方给的摘要 → 原话
        val rawSummary = if (best.depth == DEPTH_NAME_ONLY) {
            null
        } else {
            best.tag.summary?.takeIf { it.isNotBlank() }
                ?: summaryOf(best.tag.id)?.takeIf { it.isNotBlank() }
        }
        val summary = rawSummary?.let { if (it.length > SUMMARY_MAX) it.take(SUMMARY_MAX) else it }

        val text = when {
            best.depth == DEPTH_NAME_ONLY -> ""
            summary != null -> summary
            fallbackText.isNotBlank() ->
                fallbackText + if (best.depth == DEPTH_FULL) "\n（可展开原文）" else ""
            else -> NO_DETAIL
        }
        if (best.depth != DEPTH_NAME_ONLY && text.isBlank()) return null
        return RecallHit(
            tagId = best.tag.id,
            tagName = best.tag.name,
            score = best.finalScore,
            text = text,
            depth = best.depth,
            summary = summary,
            fallbackText = fallbackText,
        )
    }

    private class Scored(
        val tag: TagRecord,
        val finalScore: Float,
        val cosine: Float,
        val depth: String,
    )

    /**
     * 「相关内容」一行：告诉模型还记着别的什么话题。
     *
     * 共现过的话题往往就是用户接下来要问的，点名比让它自己想起来便宜得多。
     */
    fun formatRelated(names: List<String>): String? {
        val top = names.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(RELATED_MAX)
        if (top.isEmpty()) return null
        return "\n\n相关内容：" + top.joinToString(" / ") + "\n（要看哪个，说它的名字）"
    }

    /** 拼进注入块的整段文本。边界说明是内容的一部分，不是可选装饰。 */
    fun formatBlock(hit: RecallHit, related: List<String> = emptyList()): String = buildString {
        append("【回忆】（背景资料，不是当前任务）\n")
        if (hit.depth == DEPTH_NAME_ONLY) {
            append("关于「").append(hit.tagName).append("」的记忆（只记得话题，细节已淡）。\n")
        } else {
            append("关于「").append(hit.tagName).append("」的过往记录：\n")
            append(hit.text).append('\n')
        }
        append("注意：以上内容仅供背景参考。\n")
        append("如果用户当前的问题与它无关，请完全忽略，直接回答当前问题。\n")
        append("不要在回答里主动提起上面的内容。")
        formatRelated(related)?.let { append(it) }
    }

    private const val DEPTH_ARCHIVED = "archived"
    private const val DEPTH_NAME_ONLY = "name_only"
    private const val DEPTH_FULL = "full"
    private const val FULL_MESSAGES = 4

    /** 标签下没有用户原话时的兜底：总比空着强。 */
    const val NO_DETAIL = "（暂无更多细节）"

    /** 摘要最多带多少字：再长就不如直接给原话了。 */
    const val SUMMARY_MAX = 500

    /** 最多列几个相关内容：再多就是噪音。 */
    const val RELATED_MAX = 5

    private fun cosine(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        var na = 0f
        var nb = 0f
        val n = minOf(a.size, b.size)
        for (i in 0 until n) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        if (na == 0f || nb == 0f) return 0f
        return dot / (kotlin.math.sqrt(na) * kotlin.math.sqrt(nb))
    }
}
