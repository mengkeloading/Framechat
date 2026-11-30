package com.simplechat.app.data.session

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import mychat.framework.session.CircuitBreakerState

private val Context.sessionDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "simplechat_session",
)

/**
 * A 侧会话级熔断器（`SESSION.md` §4）。只做持久化：把 `count`/`failAt` 存 DataStore。
 * 「怎么算熔断 / 半开 / 清不」的纯逻辑在框架的 [CircuitBreakerState]（可纯 JVM 测），本类不重算。
 *
 * 只统计 `route_error` / `index_failed`（失败方与熔断器同层 App 可达）；
 * B 侧补救/格式失败不进（违反「B 无状态」，回扣 MEMORY-PLAN 的 BB1）。
 */
class CircuitBreaker(private val context: Context) {

    /** 当前是否处于降级态（读 DataStore → 纯状态机判定）。 */
    suspend fun isDegraded(conversationId: String): Boolean {
        val p = context.sessionDataStore.data.first()
        val state = stateOf(p, conversationId)
        val degraded = state.isDegraded(System.currentTimeMillis())
        // 无条件观测（不 DEBUG 门控）：每轮 B 侧构造时能看到当前会话降级态
        com.simplechat.app.log.UsageLog.record("circuit:state conv=" + conversationId + " degraded=" + degraded)
        return degraded
    }

    /** 路由成功（hit）清零。 */
    suspend fun clear(conversationId: String) {
        context.sessionDataStore.edit { p ->
            p.remove(keyCount(conversationId))
            p.remove(keyFailAt(conversationId))
        }
    }

    /** 一次失败：计数 +1、刷新 failAt，并落一条日志（供真机观测）。非 [CIRCUIT_EVENTS] 忽略。 */
    suspend fun record(conversationId: String, event: String) {
        if (event !in CIRCUIT_EVENTS) return
        context.sessionDataStore.edit { p ->
            val next = stateOf(p, conversationId).recordFailure(System.currentTimeMillis())
            p[keyCount(conversationId)] = next.count
            p[keyFailAt(conversationId)] = next.failAt
        }
        com.simplechat.app.log.UsageLog.record("circuit:record conv=" + conversationId + " event=" + event)
    }

    private fun stateOf(p: Preferences, conversationId: String): CircuitBreakerState =
        CircuitBreakerState(
            count = p[keyCount(conversationId)] ?: 0,
            failAt = p[keyFailAt(conversationId)] ?: 0L
        )

    private fun keyCount(id: String) = intPreferencesKey("circuit_count:$id")
    private fun keyFailAt(id: String) = longPreferencesKey("circuit_fail_at:$id")

    companion object {
        /** 委托给框架纯状态机，全项目单一来源（不在此各写一份）。 */
        val CIRCUIT_EVENTS: Set<String> = CircuitBreakerState.CIRCUIT_EVENTS
        val ROUTE_REASONS: Set<String> = CircuitBreakerState.ROUTE_REASONS
    }
}
