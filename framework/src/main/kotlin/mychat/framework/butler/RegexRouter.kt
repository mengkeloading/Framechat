package mychat.framework.butler
import mychat.framework.event.ReflexRouter
import mychat.framework.event.ReflexEvent

/**
 * 极速模式：纯正则/关键词匹配，同步返回，0 延迟、断网可用。
 *
 * 匹配素材与 KeywordButler 同一来源：prefix + description 里被引号包住的短语
 *（那些片段本来就是作者写的查询样本）。判定：整串包含即计分，取最高分模块；
 * 一个都不沾就 below_min，交给兜底。
 */
class RegexRouter : ButlerRouter, ReflexRouter {

    override val id: String = ID
    override val name: String = "极速路由"

    override suspend fun routeEvent(event: ReflexEvent, modules: List<ModuleMeta>): RouteResult =
        route(event.payload, modules)

    override suspend fun route(query: String, modules: List<ModuleMeta>): RouteResult {
        if (modules.isEmpty()) return RouteResult(emptyList(), "empty")
        val text = query.trim()
        if (text.isEmpty()) return RouteResult(emptyList(), "empty")

        val scores = LinkedHashMap<String, Float>()
        for (meta in modules) {
            val hits = keywordsOf(meta).count { text.contains(it) }
            if (hits > 0) scores[meta.id] = hits.toFloat()
        }
        if (scores.isEmpty()) return RouteResult(emptyList(), "below_min", scores)

        val best = scores.entries.maxByOrNull { it.value }!!
        return RouteResult(listOf(best.key), "hit", scores)
    }

    companion object {
        const val ID = "regex"

        /** 前缀 + 描述里被引号包住的短语（2~12 字）。 */
        private val QUOTED = Regex("[\"“]([^\"”]{2,12})[\"”]")

        private fun keywordsOf(meta: ModuleMeta): List<String> {
            val out = LinkedHashSet<String>()
            meta.prefix?.takeIf { it.isNotBlank() }?.let { out += it }
            QUOTED.findAll(meta.description).forEach { m ->
                val word = m.groupValues[1].trim()
                if (word.length in 2..12) out += word
            }
            return out.toList()
        }
    }
}
