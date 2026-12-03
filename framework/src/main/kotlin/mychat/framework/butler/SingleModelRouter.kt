package mychat.framework.butler
import mychat.framework.event.ReflexRouter
import mychat.framework.event.ReflexEvent

/**
 * 单核模式：用当前在线大模型兼职路由。
 *
 * 实现落在 App 侧的 [OnlineSkillSelector]（那里才有网络客户端）；这里只定义
 * 形状与 fail-open 语义：选不出（网络失败 / 模型没按格式答）就当"没路由到"，
 * 让调用方走兜底 —— 判断器坏掉不该让整轮对话失败。
 */
class SingleModelRouter(
    private val selector: OnlineSkillSelector,
) : ButlerRouter, ReflexRouter {

    override val id: String = ID
    override val name: String = "单核路由"

    override suspend fun routeEvent(event: ReflexEvent, modules: List<ModuleMeta>): RouteResult =
        route(event.payload, modules)

    override suspend fun route(query: String, modules: List<ModuleMeta>): RouteResult {
        if (modules.isEmpty()) return RouteResult(emptyList(), "empty")
        return runCatching { selector.select(query, modules) }
            .getOrNull()
            ?: RouteResult(emptyList(), "online_failed")
    }

    companion object {
        const val ID = "online_single"
    }
}
