package mychat.framework.entity

/**
 * 一次请求里的单条消息。
 *
 * 只装发出上游需要的东西：id 用于回指、role、正文、内联图片。
 * 渲染态（思考中、变体序号、ttft）一律不进这里。
 */
data class TurnMessage(
    val id: String,
    val role: Role,
    val text: String,
    val images: List<ImagePart> = emptyList(),
) {
    enum class Role { USER, ASSISTANT }

    val isUser: Boolean get() = role == Role.USER

    /** 正文为空且没有图片 = 不该发出去。 */
    val sendable: Boolean
        get() = text.isNotBlank() || images.isNotEmpty()
}

/**
 * 一张要内联发出的图片。
 *
 * data 必须是 base64 正文字节。落盘附件先 materialize 再映射，
 * 否则发出去的是空图片（v1.1.2 事故：服务端只回 unsupported image）。
 */
data class ImagePart(
    val mime: String,
    val data: String,
) {
    init {
        require(data.isNotBlank()) {
            "ImagePart.data 为空，先 materialize"
        }
    }
}
