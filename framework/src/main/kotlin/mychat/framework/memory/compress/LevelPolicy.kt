package mychat.framework.memory.compress

import kotlin.math.min

/**
 * 标签压缩策略（洋葱分层 + 双锚点触发）。
 *
 * 洋葱分层：每个标签按"最后一次归入"（[TagRecord.lastSeenAt]，缺失时回退创建时间）
 * 每闲置满 [LAYER_DAYS] 天剥一层——0=全量原文，1..4=摘要层级：
 *   0..7 天   全量区：原文直接可检索，配 10 轮滑动窗口兜底
 *   7..14 天  摘要区：超过 7 天必须压缩
 *   14..21 天 过渡区
 *   21..28 天 过渡区
 *   28 天+    极简区：继续浓缩
 * 闲置半年仍从最后一次对话算起，半年没聊过的标签照样保持内层鲜活。
 *
 * 双锚点：时间锚点（闲置 ≥ 7 天）与数据锚点（消息量超过 [DATA_MIN_CHARS] 字或
 * [DATA_MIN_MESSAGES] 条）必须同时满足才压缩；只有时间到但数据太少 → 保持全量不压。
 * [force] 是人类特权（手动整理）：无视数据锚点直接压。
 */
object LevelPolicy {
    private const val DAY_MS = 86_400_000.0

    /** 一层的厚度：闲置满 7 天剥一层。 */
    const val LAYER_DAYS = 7

    /** 数据锚点：消息总字数超过它才够格压缩。 */
    const val DATA_MIN_CHARS = 2000

    /** 数据锚点：消息条数超过它也够格压缩。 */
    const val DATA_MIN_MESSAGES = 15

    enum class Due {
        DUE,
        /** 目标层就是当前层或更细（全量区新建标签等）。 */
        AT_LEVEL,
        /** 时间到了但数据太少：保持全量不压。 */
        DATA_POOR,
    }

    data class DueResult(val level: Int?, val due: Due)

    /** 目标层：距锚点每满 [LAYER_DAYS] 天往下剥一层，夹在 0..4。 */
    fun targetLevel(lastSeenAt: Long, createdAt: Long, now: Long): Int {
        val anchor = if (lastSeenAt > 0) lastSeenAt else createdAt
        val layers = ((now - anchor) / (LAYER_DAYS * DAY_MS)).toInt()
        return layers.coerceIn(0, 4)
    }

    /**
     * 洋葱分层压缩决策：
     * - 目标层 ≤ 当前层 → 不压（[Due.AT_LEVEL]，含全量区新建标签）。
     * - 时间到但数据不达标 → 不压（[Due.DATA_POOR]），保持全量原文。
     * - 双锚点齐 → 压到 min(目标层, 当前层+1)：一次只剥一层，闲置越久剥得越深。
     * - [force] 无视数据锚点。
     */
    fun dueResult(
        currentLevel: Int,
        lastSeenAt: Long,
        createdAt: Long,
        now: Long,
        dataRich: Boolean = false,
        force: Boolean = false,
    ): DueResult {
        val target = targetLevel(lastSeenAt, createdAt, now)
        if (target <= currentLevel) return DueResult(null, Due.AT_LEVEL)
        if (!force && !dataRich) return DueResult(null, Due.DATA_POOR)
        return DueResult(min(target, currentLevel + 1), Due.DUE)
    }

    /** 目标层；不满足双锚点时返回 null。 */
    fun goalLevel(
        currentLevel: Int,
        lastSeenAt: Long,
        createdAt: Long,
        now: Long,
        dataRich: Boolean = false,
        force: Boolean = false,
    ): Int? = dueResult(currentLevel, lastSeenAt, createdAt, now, dataRich, force).level

    /** 展示层：强度高的标签要展示得更细，但展示层不影响压缩。 */
    fun displayLevel(strength: Float): Int = when {
        strength >= 1.5f -> 1
        strength >= 0.5f -> 2
        strength >= 0.2f -> 3
        else -> 4
    }

    /** 该层级对应的展示字数预算。 */
    fun targetLength(level: Int): Int = when (level) {
        1 -> 200
        2 -> 100
        3 -> 40
        else -> 12
    }

    /** 能否展开原文：压过才有得展开。 */
    fun canExpand(level: Int): Boolean = level > 0
}
