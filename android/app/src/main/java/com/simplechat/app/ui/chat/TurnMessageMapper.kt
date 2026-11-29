package com.simplechat.app.ui.chat

import com.simplechat.app.data.Attachment
import mychat.framework.entity.ImagePart
import mychat.framework.entity.TurnMessage

/**
 * UiMessage -> TurnMessage（内层）。
 *
 * 只做搬运，不做 IO。图片必须已经 materialize：
 * 宁可炸在本地，也不把空图片发上去。
 */
fun UiMessage.toTurnMessage(): TurnMessage = TurnMessage(
    id = id,
    role = toTurnRole(role),
    text = content,
    images = attachments.filter { it.isImage }.map { it.toImagePart() },
)

private fun toTurnRole(role: MessageRole): TurnMessage.Role =
    if (role == MessageRole.USER) TurnMessage.Role.USER
    else TurnMessage.Role.ASSISTANT

private fun Attachment.toImagePart(): ImagePart {
    require(data.isNotBlank()) {
        "图片未 materialize：" + name
    }
    return ImagePart(mime = mime, data = data)
}
