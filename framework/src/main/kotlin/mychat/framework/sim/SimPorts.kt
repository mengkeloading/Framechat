package mychat.framework.sim

/**
 * 可运行骨架的"接口层"：只定义边界，不含任何 Android / 网络 / 模型依赖。
 *
 * 设计原则（接口 + 假实现）：
 * - 骨架先立**端口**（这里）+ **假实现**（[SimFakes]），CI 里纯 JVM 就能跑通一条完整的 A→B 轮次；
 * - 真实内容（真嵌入 / 真工具 / 管家相似度取证）后续**填进同一套端口**，骨架不变。
 *
 * 覆盖的接缝（都已在真机验证过方向）：
 * `turnId`（SESSION.md §3.2）· 熔断（§4）· B 侧 `OutputReport`（OUTPUT.md §4.3 / B0）。
 */

/** 可注入时钟：验证熔断半开 / 时间依赖逻辑时用它，不碰 `System.currentTimeMillis`。 */
fun interface SimClock {
    fun now(): Long
}

/** 会话内 turn 序号生成（对应 App 的 `SessionState`，纯内存、可测）。 */
fun interface TurnIdGen {
    /** 返回 `conversationId#seq`，seq 会话内单调。 */
    fun next(conversationId: String): String
}
