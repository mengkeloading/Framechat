package mychat.framework.event

// [SKELETON]

import mychat.framework.butler.ButlerRouterManager
import mychat.framework.butler.ModuleMeta
import mychat.framework.butler.RouteResult

/**
 * 反射弧事件：宿主系统状态变化（剪贴板 / 网络），模块按需订阅。
 *
 * 事件不是聊天轮次 —— 不进历史、不进打标、不落库，只做一次「像不像这个模块」的路由判断。
 */
sealed interface ReflexEvent {
    val type: String

    /** 路由判断用的事件上下文（剪贴板文本 / 网络状态词）。 */
    val payload: String
}

/** 剪贴板变化。模块在 MODULE.md 里写 `subscriptions: [onClipboardChange]` 才收得到。 */
data class ClipboardEvent(val text: String) : ReflexEvent {
    override val type: String = "onClipboardChange"
    override val payload: String = text
}

/** 网络状态变化。 */
data class NetworkEvent(val online: Boolean) : ReflexEvent {
    override val type: String = "onNetworkStatusChange"
    override val payload: String = if (online) "online" else "offline"
}

/**
 * 事件路由（新插槽，不改 [mychat.framework.butler.ButlerRouter] 的冻结签名）：
 * 事件先按订阅过滤（EventBus 做），再由管家判定「这个事件像不像这个模块」。
 * 默认实现把 payload 当查询走一遍普通路由 —— 剪贴板里是代码，代码模块就该被选中。
 */
interface ReflexRouter {
    suspend fun routeEvent(event: ReflexEvent, modules: List<ModuleMeta>): RouteResult
}

/**
 * 反射弧总线：订阅过滤 → 管家中枢拦截 → 命中才派发。
 * 绝不直接群发：没订阅的事件连管家的面都见不到。
 */
class EventBus(
    private val router: ButlerRouterManager,
    private val mode: suspend () -> String?,
    private val metas: List<ModuleMeta>,
    private val onDispatch: (ReflexEvent, String) -> Unit,
) {
    /** 宿主侧发布一个事件；无订阅或管家没命中时静默返回。 */
    suspend fun publish(event: ReflexEvent) {
        val subscribed = metas.filter { event.type in it.subscriptions }
        if (subscribed.isEmpty()) return
        val result = router.routeEvent(mode(), event, subscribed)
        for (moduleId in result.modules) {
            onDispatch(event, moduleId)
        }
    }
}
