package mychat.framework.butler

/**
 * 按设置项切换技能路由器，四种模式 + 不路由。
 *
 * 为什么工厂是惰性 + 缓存：LocalVectorRouter 的模型只该加载一次，
 * 用户来回切模式不该反复读 23MB 模型；在线模式的 selector 同理。
 *
 * 旧值兼容：semantic → local_vector、keyword → regex、none → none，
 * 老设置升级后不认旧值就退回智能模式（而不是把用户静默关掉路由）。
 */
class ButlerRouterManager(
    private val factories: Map<String, () -> ButlerRouter>,
    private val defaultId: String = LocalVectorRouter.ID,
) {

    private val instances = HashMap<String, ButlerRouter>()

    /**
     * 归一化模式 id：旧 Butler id（semantic/keyword/none）映射到新四模式，
     * 未知值原样返回（调用方按默认兜底）。
     */
    fun normalizeMode(mode: String?): String = when (mode?.trim()) {
        SemanticButler.ID -> LocalVectorRouter.ID
        KeywordButler.ID -> RegexRouter.ID
        NoButler.ID -> NoneRouter.ID
        else -> mode?.takeIf { it.isNotBlank() } ?: defaultId
    }

    fun current(mode: String?): ButlerRouter {
        val key = normalizeMode(mode)
        instances[key]?.let { return it }
        val made = factories[key]?.invoke()
            ?: factories[defaultId]?.invoke()
            ?: NoneRouter()
        instances[key] = made
        return made
    }

    /**
     * 路由 + fail-open：任何路由器抛异常都当"没路由到"，让调用方走兜底。
     */
    suspend fun route(
        mode: String?,
        query: String,
        modules: List<ModuleMeta>,
    ): RouteResult = runCatching { current(mode).route(query, modules) }
        .getOrElse { RouteResult(emptyList(), "error") }
}
