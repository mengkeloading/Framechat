package mychat.framework.memory

/**
 * 活跃候选池：打标只和前 [MAX] 个"热"标签做比对，池内找不到才新建。
 *
 * 防冷门标签干扰：全库几千个标签里，绝大多数是压扁的归档残影，向量早已
 * 漂移到与当前话题无关；让提取器对它们逐一比对，既慢又会把新标签吸到
 * 错误的老标签上。热度 = 当前强度 + 最近度加成（7 天内 +1，30 天内 +0.5）。
 */
object ActivePool {
    const val MAX = 50

    private const val DAY_MS = 86_400_000L

    /** 综合热度：强度 × 衰减 + 最近度加成。 */
    fun heat(tag: TagRecord, now: Long): Float =
        TagStrength.current(tag, now) + recencyBonus(tag.lastSeenAt, now)

    private fun recencyBonus(lastSeenAt: Long, now: Long): Float = when {
        lastSeenAt <= 0 -> 0f
        now - lastSeenAt < 7 * DAY_MS -> 1f
        now - lastSeenAt < 30 * DAY_MS -> 0.5f
        else -> 0f
    }

    /** 活跃候选池：综合热度优先，其次最近归入，取前 [limit] 个（默认 [MAX]）。 */
    fun of(tags: List<TagRecord>, now: Long, limit: Int = MAX): List<TagRecord> =
        tags
            .sortedWith(compareByDescending<TagRecord> { heat(it, now) }.thenByDescending { it.lastSeenAt })
            .take(limit.coerceAtLeast(1))
}
