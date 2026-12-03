package mychat.framework.butler
import mychat.framework.event.ReflexRouter
import mychat.framework.event.ReflexEvent

/**
 * 「不自动路由」这个状态本身：只靠前缀强制，其余交给兜底。
 *
 * 为什么不用 null：null 会被当成"还没初始化"，而这是用户的明确选择 ——
 * 有一个实体才能把它写进日志、写进设置。
 */
class NoneRouter : ButlerRouter, ReflexRouter {

    override val id: String = ID
    override val name: String = "不路由"

    override suspend fun routeEvent(event: ReflexEvent, modules: List<ModuleMeta>): RouteResult =
        route(event.payload, modules)

    override suspend fun route(query: String, modules: List<ModuleMeta>): RouteResult =
        RouteResult(emptyList(), "no_butler")

    companion object {
        const val ID = "none"
    }
}
