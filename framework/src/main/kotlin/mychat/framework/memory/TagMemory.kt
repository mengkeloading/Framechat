package mychat.framework.memory

import mychat.framework.butler.Intent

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
    /** 摘要的置信度（强/中/弱）；null = 旧数据未标。 */
    val summaryConfidence: String? = null,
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
    /** active / superseded；superseded 标签只在精确匹配时召回。 */
    val status: String = "active",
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

/** 副标签判定：不关联 / 关联到某个现有标签（tag_links）。 */
sealed interface SubDecision {
    data object None : SubDecision

    data class Link(val tagId: String) : SubDecision
}

/** 一轮的打标计划：主标签决策 + 副标签关联 + 是否话题突变。 */
data class TagPlan(
    val main: TagDecision,
    val sub: SubDecision,
    val mutated: Boolean,
)

object Tagger {

    /** 严进：主候选与现有标签最高余弦达到它才合并，否则新建。 */
    const val MAIN_MERGE_MIN = 0.80f

    /** 宽出：副候选与主标签向量超过它 → 副候选并入主标签话题，不产生关联。 */
    const val SUB_MAIN_MIN = 0.50f

    /** 宽出：副候选与某个现有标签超过它 → 主标签与之建立 tag_links。 */
    const val SUB_EXISTING_MIN = 0.60f

    /** 突变：本轮 Input 与上一轮 Input 余弦低于它 → 切断对上一轮标签的继承。 */
    const val MUTATE_MIN = 0.45f

    /** 上限：标签表膨胀会让每轮多算 N 次余弦。 */
    const val MAX_TAGS = 200

    /** 超过这个长度的"否定"更可能是在讲别的事，按正常话题处理。 */
    const val NEGATIVE_MAX_LENGTH = 15

    /** 没有信息量的寒暄：给它们建标签只会把目录塞满。 */
    val NO_INFO_WORDS = listOf("你好", "在吗", "谢谢", "好的", "嗯", "哦", "哈", "再见")

    /** 空提取挂靠窗口：半小时内归入过的标签才算「活跃」。 */
    const val RECENT_ATTACH_MS = 30 * 60_000L

    /** 比这还短的输入不可能是一个话题。 */
    const val NO_INFO_MAX_LENGTH = 2

    /**
     * 打标计划（纯函数）：清洗后的 Input/Output 文本 + 本轮 Input 向量 +
     * Output 向量 + 上一轮 Input 向量（VM 暂存，无上一轮传 null）+ 标签快照。
     *
     * - 突变检测：与上一轮 Input 余弦 < [MUTATE_MIN] → 话题突变，
     *   调用方须切断对上一轮标签的继承（不建继承链）。
     * - 主标签（严进）：Input 提取出 mainCandidate 才判；最高余弦
     *   >= [MAIN_MERGE_MIN] 合并，否则新建；mainCandidate 为空则跳过。
     * - 副标签（宽出）：Output 提取出 subCandidate 才判；与主标签向量
     *   > [SUB_MAIN_MIN] 视为并入主标签（不关联）；否则与某个现有标签
     *   > [SUB_EXISTING_MIN] 则关联（tag_links）。
     * - 闲聊门禁：意图为 chat 且无英文技术词/生活实体 → Skip(chat_no_topic)。
     * - 空提取挂靠：提不出名字且兜底名也为空时，归到半小时内活跃过的标签；
     *   池里没有才 Skip(no_info)。
     * - 一轮至多 1 主 + 1 副，多余的在这一层就不存在。
     */
    fun plan(
        inputText: String,
        outputText: String,
        query: FloatArray,
        subQuery: FloatArray?,
        prevInput: FloatArray?,
        tags: List<TagRecord>,
        extractor: TagNameExtractor = RegexTagNameExtractor,
        intent: String? = null,
        properNounMatcher: ProperNounMatcher = RegexProperNounMatcher,
        now: Long = System.currentTimeMillis(),
        mainMergeMin: Float = MAIN_MERGE_MIN,
        subMainMin: Float = SUB_MAIN_MIN,
        subExistingMin: Float = SUB_EXISTING_MIN,
        mutateMin: Float = MUTATE_MIN,
        maxTags: Int = MAX_TAGS,
    ): TagPlan {
        val mutated = prevInput != null && cosine(query, prevInput) < mutateMin

        // "不对，不是这个"是对上一轮的纠正，不是新话题：短句否定一律不建标签
        if (inputText.trim().length <= NEGATIVE_MAX_LENGTH && MemoryFeedback.isNegative(inputText)) {
            return TagPlan(TagDecision.Skip(0f, "negative_statement"), SubDecision.None, mutated)
        }

        // 寒暄与超短句：没有话题可言，建出来就是噪音
        val trimmed = inputText.trim()
        if (trimmed.length <= NO_INFO_MAX_LENGTH || NO_INFO_WORDS.any { trimmed == it }) {
            return TagPlan(TagDecision.Skip(0f, "no_info"), SubDecision.None, mutated)
        }

        // 闲聊门禁：管家判成闲聊、且没有英文技术词/生活实体 → 纯寒暄，不打标。
        // intent 由调用方（TagMemoryService）经 IntentProvider 解析后传入；
        // fail-open：解析失败当未知，不门禁。
        if (intent == Intent.CHAT.id && properNounHits(inputText, properNounMatcher).isEmpty()) {
            return TagPlan(TagDecision.Skip(0f, "chat_no_topic"), SubDecision.None, mutated)
        }

        val mainName = extractor.extract(inputText)
        // 同名强制合并：候选词与现有标签名完全一致（忽略大小写）→ 直接归入老标签，跳过 embedding
        val sameNameTag = mainName?.let { name ->
            tags.firstOrNull { it.name.equals(name, ignoreCase = true) && it.status == "active" }
        }
        // 字面包含补丁：候选词与现有标签有明确包含关系（双向子串或 ≥2 字公共子串）→
        // 即使向量没到阈值也强制归入，缓解同话题分裂（如「协程代码」与「Kotlin 协程」）
        val overlapTag = mainName?.let { name ->
            tags.firstOrNull { it.status == "active" && literalOverlap(name, it.name) }
        }
        val best = tags.maxByOrNull { cosine(query, it.vector) }
        val main = when {
            // 规则没抽到词不等于没话题：向量兜底 —— 够像就归入现有标签，
            // 否则用兜底名建名，不让这一轮彻底失忆
            mainName == null -> planNoName(trimmed, best, query, extractor, tags, mainMergeMin, maxTags, tags.size, now)
            sameNameTag != null -> TagDecision.Assign(sameNameTag.id, 1.0f)
            overlapTag != null -> TagDecision.Assign(overlapTag.id, cosine(query, overlapTag.vector))
            best != null && cosine(query, best.vector) >= mainMergeMin ->
                TagDecision.Assign(best.id, cosine(query, best.vector))
            tags.size >= maxTags -> TagDecision.LimitReached(best?.let { cosine(query, it.vector) } ?: 0f)
            else -> TagDecision.Create(mainName, best?.let { cosine(query, it.vector) } ?: 0f, reason = if (tags.isEmpty()) "first" else null)
        }

        val sub = planSub(outputText, subQuery, main, best, query, tags, extractor, subMainMin, subExistingMin)
        return TagPlan(main, sub, mutated)
    }

    /**
     * 字面包含关系：去空格后一方含另一方，或公共子串 ≥2 字。
     *
     * 只对两边都 ≥4 字的标签生效：短名太泛（「话题二」与「话题三」共享
     * 「话题」），包含关系没有信息量。
     * 标签名都 ≤15 字，DP 求最长公共子串的开销可忽略。
     */
    private fun literalOverlap(a: String, b: String): Boolean {
        if (minOf(a.length, b.length) < 4) return false
        val x = a.replace(" ", "")
        val y = b.replace(" ", "")
        if (x.isEmpty() || y.isEmpty()) return false
        if (x.contains(y) || y.contains(x)) return true
        val n = x.length
        val m = y.length
        var best = 0
        var prev = IntArray(m + 1)
        for (i in 1..n) {
            val cur = IntArray(m + 1)
            for (j in 1..m) {
                if (x[i - 1] == y[j - 1]) {
                    cur[j] = prev[j - 1] + 1
                    if (cur[j] > best) best = cur[j]
                }
            }
            prev = cur
        }
        return best >= 2
    }

    /** 规则提不出名字时的向量兑底；见 [plan]。 */
    private fun planNoName(
        trimmed: String,
        best: TagRecord?,
        query: FloatArray,
        extractor: TagNameExtractor,
        tags: List<TagRecord>,
        mainMergeMin: Float,
        maxTags: Int,
        tagCount: Int,
        now: Long,
    ): TagDecision {
        val fallback = extractor.fallbackName(trimmed)
        if (fallback == null) {
            // 提取为空不直接 Skip：半小时内归入过的标签优先挂靠，记忆不断档。
            // 挂靠不设相似度门槛（「强行挂靠」），但池外/陈年标签不参与。
            val recent = tags.filter {
                it.status == "active" && it.lastSeenAt > 0 && now - it.lastSeenAt < RECENT_ATTACH_MS
            }.maxByOrNull { it.lastSeenAt }
            if (recent != null) return TagDecision.Assign(recent.id, cosine(query, recent.vector))
            return TagDecision.Skip(0f, "no_info")
        }
        if (tagCount >= maxTags) return TagDecision.LimitReached(best?.let { cosine(query, it.vector) } ?: 0f)
        // 与现有标签够像 → 归入，内容留在老标签下；否则用兑底名新建
        return if (best != null && cosine(query, best.vector) >= mainMergeMin) {
            TagDecision.Assign(best.id, cosine(query, best.vector))
        } else {
            TagDecision.Create(fallback, best?.let { cosine(query, it.vector) } ?: 0f, reason = if (tagCount == 0) "first" else null)
        }
    }

    /** 副标签判定；见 [plan] 的宽出规则。 */
    private fun planSub(
        outputText: String,
        subQuery: FloatArray?,
        main: TagDecision,
        best: TagRecord?,
        query: FloatArray,
        tags: List<TagRecord>,
        extractor: TagNameExtractor,
        subMainMin: Float,
        subExistingMin: Float,
    ): SubDecision {
        if (extractor.extract(outputText) == null || subQuery == null) return SubDecision.None
        // 主标签没打上（寒暄/否定）：这一轮没有话题，副标签不单独存在
        if (main is TagDecision.Skip) return SubDecision.None
        // 主标签向量：归入时取目标标签，新建时就是本轮输入向量
        val mainVec = (main as? TagDecision.Assign)?.let { best?.vector } ?: query
        if (cosine(subQuery, mainVec) > subMainMin) return SubDecision.None
        val other = tags.maxByOrNull { cosine(subQuery, it.vector) }
        val mainId = (main as? TagDecision.Assign)?.tagId
        if (other != null && other.id != mainId && cosine(subQuery, other.vector) > subExistingMin) {
            return SubDecision.Link(other.id)
        }
        return SubDecision.None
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
    /** 摘要置信度（强/中/弱）；null = 未标注。弱 → formatBlock 加 [存疑]。 */
    val confidence: String? = null,
)

object Recall {

    /**
     * 低于它不注入。
     *
     * 0.55 太松——BGE 短中文里"沾边"轻松就能过 0.55，结果是模型被无关旧内容带偏。
     * 真实相关的同话题句子一般在 0.65~0.8，所以门槛定在 0.68：
     * **宁可少注入，不可错注入。**
     *
     * ⚠️ 归入门槛是 [Tagger.MAIN_MERGE_MIN]（0.80）：能归入的消息必然够召回，
     * 不再有"归了却不召回"的空档 —— 错召回比漏召回伤得多，宁可新建也不勉强归入。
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
            if (tag.status == "superseded") return@mapNotNull null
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
     * 「相关标签」一行：只列名字，不展开正文 —— 展开是点名时的另一条路。
     *
     * 共现过的话题往往就是用户接下来要问的，点名比让它自己想起来便宜得多。
     */
    fun formatRelated(names: List<String>): String? {
        val top = names.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(RELATED_MAX)
        if (top.isEmpty()) return null
        return "\n\n相关标签：[" + top.joinToString(", ") + "]"
    }

    /** 拼进注入块的整段文本。边界说明是内容的一部分，不是可选装饰。 */
    fun formatBlock(hit: RecallHit, related: List<String> = emptyList()): String = buildString {
        if (hit.confidence == "弱") append("[存疑] ")
        append("【回忆】（背景资料，不是当前任务）\n")
        when {
            hit.depth == DEPTH_ARCHIVED ->
                append("关于「").append(hit.tagName).append("」的记忆（已归档）。\n")
            hit.depth == DEPTH_NAME_ONLY ->
                append("关于「").append(hit.tagName).append("」的记忆（只记得话题，细节已淡）。\n")
            else -> {
                append("关于「").append(hit.tagName).append("」的过往记录：\n")
                append(hit.text).append('\n')
            }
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
