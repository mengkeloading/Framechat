package mychat.framework.butler

// [SKELETON]

/**
 * 技能路由器：本轮「该注入哪些技能模块」的决策者。
 *
 * 为什么从 [Butler] 里拆出来：Butler 混着 classify / normalize / judge / similarity
 * 五件事，而"选技能"只有四种可选实现（正则 / 本地向量 / 在线单核 / 在线双核），
 * 切换点只该影响这一件事，其余职责不该跟着换。
 *
 * 无状态契约：[route] 只吃 query 与 modules，历史上下文一律不许进 ——
 * 路由是「这一句话像不像这个技能」的纯判断，带上历史只会把上一轮的语义带进来。
 */
interface ButlerRouter {
    // 积木法则：接口即插槽，签名冻结；换路由实现（如 OnnxRouter）只动 App.kt 工厂 Map。

    val id: String

    val name: String

    /**
     * 选出该注入的技能。空列表 = 交给兜底（全量 hasSkill）。
     *
     * suspend 是为了容纳在线模式（单核 / 双核要发网络请求）；本地实现
     * 直接 return，不产生挂起点。
     */
    suspend fun route(query: String, modules: List<ModuleMeta>): RouteResult
}

/**
 * 在线选技能的端口：框架只定义形状，实现落在 App 侧（那里才有网络客户端）。
 *
 * 返回 null = 这一路没选出结果（网络失败 / 模型没按格式答），调用方走兜底。
 */
fun interface OnlineSkillSelector {
    suspend fun select(query: String, modules: List<ModuleMeta>): RouteResult?
}
