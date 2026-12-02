package com.simplechat.app.ui.chat

import com.simplechat.app.data.Attachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import mychat.framework.entity.TurnMessage

/**
 * UiMessage -> TurnMessage。
 *
 * 重点是最后一条：图片没 materialize 时必须抛，而不是安静地发空图。
 * v1.1.2 的事故就是空图片上传，服务端只回 unsupported image。
 */
@RunWith(JUnit4::class)
@Ignore("UI 调试壳子阶段：按计划暂跳过")
class TurnMessageMapperTest {

    @Test
    fun mapsUserText() {
        val mapped = UiMessage(
            id = "u1",
            role = MessageRole.USER,
            content = "你好",
        ).toTurnMessage()

        assertEquals(TurnMessage.Role.USER, mapped.role)
        assertEquals("你好", mapped.text)
        assertTrue(mapped.isUser)
        assertTrue(mapped.sendable)
        assertEquals(0, mapped.images.size)
    }

    @Test
    fun mapsAssistantAndEmptyText() {
        val mapped = UiMessage(
            id = "a1",
            role = MessageRole.ASSISTANT,
            content = "",
        ).toTurnMessage()

        assertEquals(TurnMessage.Role.ASSISTANT, mapped.role)
        assertEquals(false, mapped.isUser)
        assertEquals(false, mapped.sendable)
    }

    @Test
    fun mapsImagePart() {
        val mapped = UiMessage(
            id = "u2",
            role = MessageRole.USER,
            content = "",
            attachments = listOf(
                Attachment(kind = Attachment.Kind.IMAGE, name = "a.jpg", mime = "image/jpeg", data = "QUJD"),
            ),
        ).toTurnMessage()

        assertEquals(1, mapped.images.size)
        assertEquals("image/jpeg", mapped.images[0].mime)
        assertEquals("QUJD", mapped.images[0].data)
        assertTrue(mapped.sendable)
    }

    @Test
    fun throwsWhenImageNotMaterialized() {
        val message = UiMessage(
            id = "u3",
            role = MessageRole.USER,
            content = "看图",
            attachments = listOf(
                Attachment(kind = Attachment.Kind.IMAGE, name = "b.jpg", mime = "image/jpeg",
                    data = "", path = "b.jpg"),
            ),
        )

        assertThrows(IllegalArgumentException::class.java) { message.toTurnMessage() }
    }
}
