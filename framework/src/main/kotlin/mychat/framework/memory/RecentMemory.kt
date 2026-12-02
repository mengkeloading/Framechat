package mychat.framework.memory

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 标签下最近一条原文的快照。 */
data class RecentItem(val id: String, val text: String, val at: Long)

/**
 * 「最近原文」：摘要天然滞后 —— 这一轮刚聊的内容还压在 L0，摘要还停在上一版。
 *
 * 规则很窄：
 * - 同一个会话里召回：只给摘要（用户自己刚说过的话不用复述）
 * - **跨会话**召回：摘要 + 最近两条原文（带时间），补上摘要落后那一段
 */
object RecentMemory {

    const val MAX = 2

    /** 追加一条，只留最近 [MAX] 条。 */
    fun append(existing: List<RecentItem>, item: RecentItem): List<RecentItem> =
        (existing + item).takeLast(MAX)

    /** 存库形态：`[{"id":"m1","text":"…","at":1700000000000}]`。 */
    fun encode(items: List<RecentItem>): String =
        items.joinToString(separator = ",", prefix = "[", postfix = "]") { item ->
            "{\"id\":\"" + esc(item.id) + "\",\"text\":\"" + esc(item.text) +
                "\",\"at\":" + item.at + "}"
        }

    fun decode(raw: String?): List<RecentItem> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { parse(raw) }.getOrDefault(emptyList())
    }

    /**
     * 跨会话才追加「最近」。同会话内摘要本来就最新，再说一遍只是浪费。
     *
     * @param sessionStartedAt 当前会话的创建时间；0 表示不知道，按跨会话处理
     */
    fun format(
        summary: String?,
        recent: List<RecentItem>,
        lastSeenAt: Long,
        sessionStartedAt: Long,
        now: Long = System.currentTimeMillis(),
    ): String? {
        val body = summary?.takeIf { it.isNotBlank() }
        val showRecent = recent.isNotEmpty() &&
            (sessionStartedAt <= 0 || lastSeenAt < sessionStartedAt)
        if (!showRecent) return body
        val lines = recent.joinToString("\n") { "[" + stamp(it.at, now) + "] " + it.text }
        return buildString {
            if (body != null) append(body).append("\n\n")
            append("最近：\n").append(lines)
        }
    }

    /** 时间戳：今天只给时分，跨天带上日期。 */
    fun stamp(at: Long, now: Long): String {
        val zone = ZoneId.systemDefault()
        val t = Instant.ofEpochMilli(at).atZone(zone)
        val n = Instant.ofEpochMilli(now).atZone(zone)
        return if (t.toLocalDate() == n.toLocalDate()) {
            "%02d:%02d".format(t.hour, t.minute)
        } else {
            "%d-%02d-%02d %02d:%02d".format(
                t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute
            )
        }
    }

    private fun esc(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

    private fun parse(raw: String): List<RecentItem> {
        val out = mutableListOf<RecentItem>()
        for (m in ITEM.findAll(raw)) {
            out += RecentItem(
                id = m.groupValues[1],
                text = m.groupValues[2]
                    .replace("\\n", "\n")
                    .replace("\\\"", "\"")
                    .replace("\\\\", "\\"),
                at = m.groupValues[3].toLongOrNull() ?: 0L,
            )
        }
        return out.takeLast(MAX)
    }

    private val ITEM = Regex(
        "\\{\"id\":\"([^\"]*)\",\"text\":\"((?:[^\"\\\\]|\\\\.)*)\",\"at\":(\\d+)\\}"
    )
}

/**
 * 「刚才 / 最近 / 上次」这类时间指代。
 *
 * 这类话根本没有话题词，向量相似度必然很低 —— 指望召回命中是错的。
 * 它要的是「最近发生了什么」，直接给最近两条原文，比任何相似度都准。
 *
 * 人类特权（强制穿透）：时段型时间词（「上个月」「半年前」）无视滑动窗口与
 * 洋葱分层，直接检索该时段内标签的最新摘要或原文注入。
 */
object TimeWords {
    private val RECENT = Regex("刚才|刚刚|最近|上次|之前|前面|上一次")
    private val PERIOD = Regex(
        "昨天|前天|上周|上个月|上月|前年|半年前|三个月前|一个月前|一年前",
    )

    fun matches(text: String): Boolean =
        RECENT.containsMatchIn(text) || PERIOD.containsMatchIn(text)

    private fun dayStart(d: LocalDate): Long =
        d.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private val dayMs = 86_400_000L

    /**
     * 时段型时间词 → [start, end) 毫秒区间；不是时段词返回 null。
     * 「昨天/前天/上周/上个月」按日历日算；「半年前/一年前」按滚动区间算。
     */
    fun periodOf(text: String, now: Long): LongArray? {
        val today = Instant.ofEpochMilli(now)
            .atZone(ZoneId.systemDefault()).toLocalDate()
        return when {
            text.contains("昨天") -> longArrayOf(dayStart(today.minusDays(1)), dayStart(today))
            text.contains("前天") -> longArrayOf(dayStart(today.minusDays(2)), dayStart(today.minusDays(1)))
            text.contains("上周") -> longArrayOf(dayStart(today.minusDays(14)), dayStart(today.minusDays(7)))
            text.contains("上个月") || text.contains("上月") -> {
                val first = today.withDayOfMonth(1)
                val prev = first.minusMonths(1)
                longArrayOf(dayStart(prev), dayStart(first))
            }
            text.contains("半年前") -> longArrayOf(now - 240L * dayMs, now - 120L * dayMs)
            text.contains("一年前") || text.contains("前年") -> longArrayOf(now - 400L * dayMs, now - 330L * dayMs)
            text.contains("三个月前") -> longArrayOf(now - 120L * dayMs, now - 90L * dayMs)
            text.contains("一个月前") -> longArrayOf(now - 60L * dayMs, now - 30L * dayMs)
            else -> null
        }
    }

    /**
     * 时段内检索：lastSeenAt 落在 [periodStart, periodEnd) 的标签，按最近归入排序，
     * 取前 [limit] 个，每个给最新摘要（没有摘要才回落最近一条原文）。
     * 无视滑动窗口与洋葱分层：人类特权强制穿透。
     */
    fun buildInPeriod(
        tags: List<TagRecord>,
        periodStart: Long,
        periodEnd: Long,
        now: Long,
        summaryOf: (String) -> String? = { null },
        limit: Int = 2,
    ): String? {
        val hits = tags
            .filter {
                it.lastSeenAt > 0 && it.lastSeenAt in periodStart until periodEnd &&
                    it.status != "superseded"
            }
            .sortedByDescending { it.lastSeenAt }
            .take(limit)
        val lines = hits.mapNotNull { tag ->
            val body = summaryOf(tag.id)?.takeIf { it.isNotBlank() }
                ?: tag.summary?.takeIf { it.isNotBlank() }
                ?: tag.recent.lastOrNull()?.let { RecentMemory.stamp(it.at, now) + " " + it.text }
            body?.let { "「${tag.name}」" + body }
        }
        if (lines.isEmpty()) return null
        return "时段记录：\n" + lines.joinToString("\n")
    }

    /**
     * 取最近出现过（lastSeenAt 最新）的两个标签，拼成「最近」块。
     * 没有原文可给时返回 null —— 宁可不提，也不要给一句空话。
     */
    fun build(tags: List<TagRecord>, now: Long, limit: Int = 2): String? {
        val recent = tags
            .filter { it.recent.isNotEmpty() }
            .sortedByDescending { it.lastSeenAt }
            .take(limit)
        if (recent.isEmpty()) return null
        val lines = recent.flatMap { tag ->
            tag.recent.map { "「" + tag.name + "」[" + RecentMemory.stamp(it.at, now) + "] " + it.text }
        }
        return "最近：\n" + lines.joinToString("\n")
    }
}
