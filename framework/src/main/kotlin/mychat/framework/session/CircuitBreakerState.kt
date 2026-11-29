package mychat.framework.session

/**
 * 会话级熔断状态机（`SESSION.md` §4 的纯逻辑部分）。零 Android 依赖，可纯 JVM 测。
 *
 * App 侧 `CircuitBreaker` 只负责把 `count`/`failAt` 持久化到 DataStore，
 * 「怎么算熔断 / 半开 / 该不该清」全在这里，避免两处各写一遍。
 *
 * 判据（SESSION.md §4）：只有失败方与熔断器同层（App）的事件才进统计
 * （`route_error` / `index_failed`）；B 侧补救/格式失败不进（回扣 MEMORY-PLAN 的 BB1）。
 */
data class CircuitBreakerState(
    /** 连续失败计数；`hit`（成功）清零。 */
    val count: Int = 0,
    /** 最近一次失败的时刻（毫秒）；半开计时以此为基准。 */
    val failAt: Long = 0L
) {
    /**
     * 当前是否处于降级（熔断）态。
     * - `count < threshold`：未熔断。
     * - 距上次失败未满 [halfOpenMillis]：仍熔断。
     * - 超过 [halfOpenMillis]：半开，放一个探测请求通过（返回 false）。
     */
    fun isDegraded(now: Long, threshold: Int = THRESHOLD, halfOpenMillis: Long = HALF_OPEN_MILLIS): Boolean {
        if (count < threshold) return false
        return now - failAt < halfOpenMillis
    }

    /** 一次失败：计数 +1 并刷新 failAt。 */
    fun recordFailure(now: Long): CircuitBreakerState =
        copy(count = count + 1, failAt = now)

    /** 路由成功（hit）清零。 */
    fun clear(): CircuitBreakerState = CircuitBreakerState()

    companion object {
        const val THRESHOLD = 2
        const val HALF_OPEN_MILLIS = 10L * 60_000L

        /** 哪些事件进熔断（都须失败方与熔断器同层 App 可达）。 */
        val CIRCUIT_EVENTS: Set<String> = setOf("route_error", "index_failed")

        /**
         * `RouteResult.reason` → 熔断事件的唯一映射（撞车点 #3 / HH2）：
         * 只有 `reason == "error"` 记一次 `route_error`；`empty` / `below_min` 等不进。
         * 这张表全项目只在此定义一处，其余代码引用它，不各自写字符串比较。
         */
        val ROUTE_REASONS: Set<String> = setOf("error")
    }
}
