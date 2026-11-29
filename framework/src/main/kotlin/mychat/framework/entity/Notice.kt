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
}
