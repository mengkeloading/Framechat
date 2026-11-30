package mychat.framework.entity

/**
 * 内层唯一允许产出的"用户可见文字"。
 *
 * 内层只给原因和数量，措辞与资源字符串由外层决定，
 * 这样 framework 里永远不会出现 Res.get / R.string。
 */
sealed interface Notice {

    /** 有附件被跳过。 */
    data class AttachmentsSkipped(
        val reason: Reason,
        val count: Int,
    ) : Notice {
        enum class Reason {
            /** 服务商不支持这种附件。 */
            UNSUPPORTED,
            /** 图片读不出来：坏图，或格式不收且转不了。 */
            UNREADABLE,
            /** 当前模型不支持看图。 */
            NO_VISION,
        }
    }

    /** 组装完发现没有一条可以发出去的消息。 */
    object NoSendableMessages : Notice

    // ── 输出侧（`OUTPUT.md` §4.2，BB2 分侧：挂助手消息，每侧上限 1 条） ──

    /** ⑤ 补救后仍缺格式（`FormatCheck` 的 required 未全命中）。 */
    data class FormatNotMet(val moduleName: String) : Notice

    /** 补救调用失败 / 超时（[reason] 供日志，UI 文案固定、不依赖它）。 */
    data class RemediationFailed(val reason: String? = null) : Notice

    /** 跨轮降级：`HookSession.degraded == true`（A 侧熔断位）时本轮附。 */
    data class OutputDegraded(val reason: String? = null) : Notice

    /** 正文被 HIDE 删光且无过程块 → 回落原文。 */
    object OutputFallback : Notice
}

/**
 * 输出侧 Notice 的**优先级**（`OUTPUT.md` §4.2）：
 * `OutputDegraded > RemediationFailed > FormatNotMet > OutputFallback`，每侧只留最高一条。
 * 纯函数、零 Android：多候选取最高，供 `OutputReport.notice` 与 UI 共用。
 */
object NoticePriority {
    /** 输出侧候选（输入侧 [Notice.AttachmentsSkipped]/[Notice.NoSendableMessages] 不参与）。 */
    fun highestOutput(vararg candidates: Notice?): Notice? {
        var best: Notice? = null
        var bestRank = Int.MAX_VALUE
        for (c in candidates) {
            val r = rank(c)
            if (r != null && r < bestRank) {
                best = c
                bestRank = r
            }
        }
        return best
    }

    /** 输出侧优先级（0 最高）；非输出侧返回 null（不参与排序）。 */
    private fun rank(n: Notice?): Int? = when (n) {
        is Notice.OutputDegraded -> 0
        is Notice.RemediationFailed -> 1
        is Notice.FormatNotMet -> 2
        is Notice.OutputFallback -> 3
        else -> null
    }
}
