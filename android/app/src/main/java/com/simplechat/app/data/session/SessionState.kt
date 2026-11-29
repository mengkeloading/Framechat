package com.simplechat.app.data.session

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 会话内单调 turn 序号（SESSION.md §3.2）。内存、随进程生灭；
 * 重启归零是刻意的——跨重启段用 `conversationId` + 会话 `created_at` 对齐，不靠这里持久化。
 */
class SessionState {

    private val seqByConversation = ConcurrentHashMap<String, AtomicInteger>()

    /** 返回 `conversationId#seq`，seq 从 1 开始，会话内单调递增。 */
    fun nextTurnId(conversationId: String): String {
        val seq = seqByConversation.getOrPut(conversationId) { AtomicInteger(0) }.incrementAndGet()
        return "$conversationId#$seq"
    }
}
