package mychat.framework.butler
import mychat.framework.event.ReflexRouter
import mychat.framework.event.ReflexEvent

/**
 * 双核模式：先发一个专门的极速小模型做路由判断，再让大模型生成。
 *
 * 与 [SingleModelRouter] 的差别只在 selector 指向谁（小模型端点 vs 主模型），
 * 判定与 fail-open 语义相同。
 */
class DualModelRouter(
    private val selector: OnlineSkillSelector,
) : ButlerRouter, ReflexRouter {

    override val id: String = ID
    override val name: String = "双核路由"

    override suspend fun routeEvent(event: ReflexEvent, modules: List<ModuleMeta>): RouteResult =
        route(event.payload, modules)

    override suspend fun route(query: String, modules: List<ModuleMeta>): RouteResult {
        if (modules.isEmpty()) return RouteResult(emptyList(), "empty")
        return runCatching { selector.select(query, modules) }
            .getOrNull()
            ?: RouteResult(emptyList(), "online_failed")
    }

    companion object {
        const val ID = "online_dual"
    }
}
