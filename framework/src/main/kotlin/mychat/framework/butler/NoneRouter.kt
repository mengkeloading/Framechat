package mychat.framework.butler

/**
 * 「不自动路由」这个状态本身：只靠前缀强制，其余交给兜底。
 *
 * 为什么不用 null：null 会被当成"还没初始化"，而这是用户的明确选择 ——
 * 有一个实体才能把它写进日志、写进设置。
 */
class NoneRouter : ButlerRouter {

    override val id: String = ID
    override val name: String = "不路由"

    override suspend fun route(query: String, modules: List<ModuleMeta>): RouteResult =
        RouteResult(emptyList(), "no_butler")

    companion object {
        const val ID = "none"
    }
}
