package com.simplechat.app.data.session

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

private val Context.sessionDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "simplechat_session",
)

/**
 * A 侧会话级熔断器（SESSION.md §4）。状态持久化在 DataStore，掉电不丢。
 *
 * 只统计 `route_error` / `index_failed`——两者失败方与熔断器同层（App），可达；
 * B 侧补救/格式失败**不进**（要 B 回写 App 会话状态，违反「B 无状态」，回扣 MEMORY-PLAN 的 BB1）。
 *
 * 框架只读 `HookSession.degraded`，不计数、不持有本类（SESSION.md §4 分层表）。
 */
class CircuitBreaker(private val context: Context) {

    /** 连续失败达到该值即熔断。 */
    private val threshold = 2

    /** 半开：距上次失败满该时长后放一个探测请求通过。 */
    private val halfOpenMillis = 10L * 60_000L

    suspend fun isDegraded(conversationId: String): Boolean {
        val p = context.sessionDataStore.data.first()
        val count = p[keyCount(conversationId)] ?: 0
        if (count < threshold) return false
        val failAt = p[keyFailAt(conversationId)] ?: 0L
        return System.currentTimeMillis() - failAt < halfOpenMillis
    }

    /** 路由成功（hit）清零。 */
    suspend fun clear(conversationId: String) {
        context.sessionDataStore.edit { p ->
            p.remove(keyCount(conversationId))
            p.remove(keyFailAt(conversationId))
        }
    }

    /** 一次失败：计数 +1 并刷新 failAt。非 [CIRCUIT_EVENTS] 的事件忽略。 */
    suspend fun record(conversationId: String, event: String) {
        if (event !in CIRCUIT_EVENTS) return
        context.sessionDataStore.edit { p ->
            p[keyCount(conversationId)] = (p[keyCount(conversationId)] ?: 0) + 1
            p[keyFailAt(conversationId)] = System.currentTimeMillis()
        }
    }

    private fun keyCount(id: String) = intPreferencesKey("circuit_count:$id")
    private fun keyFailAt(id: String) = longPreferencesKey("circuit_fail_at:$id")

    companion object {
        /** SESSION.md §4 判据：哪些事件进熔断（都须失败方与熔断器同层 App 可达）。 */
        val CIRCUIT_EVENTS: Set<String> = setOf("route_error", "index_failed")

        /**
         * RouteResult.reason → 熔断事件的唯一映射（撞车点 #3 / HH2）：
         * 只有 `reason == "error"` 记一次 `route_error`；`empty` / `below_min` 等不进。
         * 这张表**只在此定义一处**，其余代码引用它，不各自写字符串比较。
         */
        val ROUTE_REASONS: Set<String> = setOf("error")
    }
}
