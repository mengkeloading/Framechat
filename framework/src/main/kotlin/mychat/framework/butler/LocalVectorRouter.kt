package mychat.framework.butler
import mychat.framework.event.ReflexRouter
import mychat.framework.event.ReflexEvent

import mychat.framework.embedding.Candidate
import mychat.framework.embedding.ModuleRouter
import mychat.framework.embedding.TextEmbedder
import mychat.framework.embedding.Vectors

/**
 * 智能模式：本地小模型向量匹配（bge-small），判定算法就是 ModuleRouter.decide。
 *
 * 由原 SemanticButler 的路由职责平移而来：查询向量 + 模块文档候选，余弦 +
 * 相对排序（MIN_SCORE / MIN_MARGIN）。同步返回 —— 向量计算全在本地。
 */
class LocalVectorRouter(
    private val embedder: TextEmbedder,
) : ButlerRouter, ReflexRouter {

    override val id: String = ID
    override val name: String = "智能路由"

    private class Cached(val text: String, val vector: FloatArray)

    private val cache = HashMap<String, Cached>()

    override suspend fun routeEvent(event: ReflexEvent, modules: List<ModuleMeta>): RouteResult =
        route(event.payload, modules)

    override suspend fun route(query: String, modules: List<ModuleMeta>): RouteResult {
        if (modules.isEmpty()) return RouteResult(emptyList(), "empty")
        // 模型未就绪时不能拿错误分数当结论：那是"还没准备好"，不是"都不像"
        if (!embedder.ready) return RouteResult(emptyList(), "not_ready")
        val queryVector = embedder.embedQuery(query)
            ?: return RouteResult(emptyList(), "no_vector")
        val candidates = modules.mapNotNull { meta -> candidateOf(queryVector, meta) }
        if (candidates.isEmpty()) return RouteResult(emptyList(), "no_vector")

        val decision = ModuleRouter.decide(queryVector, candidates)
        val scores = ModuleRouter.rank(queryVector, candidates).associate { it.name to it.score }
        return RouteResult(decision.modules, decision.reason, scores)
    }

    /**
     * 一个模块的候选向量：有 sampleQueries 时对每条示例各建向量，
     * 取与查询余弦最高的那条；margin 判断只看这一个分数。
     */
    private fun candidateOf(queryVector: FloatArray, meta: ModuleMeta): Candidate? {
        if (meta.sampleQueries.isEmpty()) {
            return vectorOf(meta)?.let { Candidate(meta.id, it) }
        }
        val vectors = meta.sampleQueries.mapNotNull { sample -> sampleVector(meta.id, sample) }
        if (vectors.isEmpty()) return vectorOf(meta)?.let { Candidate(meta.id, it) }
        val best = vectors.maxByOrNull {
            Vectors.cosine(queryVector, it)
        } ?: return null
        return Candidate(meta.id, best)
    }

    /** 示例向量按 (模块 id, 示例文本) 缓存，示例改了就重算。 */
    private fun sampleVector(id: String, sample: String): FloatArray? {
        val key = id + "#" + sample
        cache[key]?.let { if (it.text == sample) return it.vector }
        val vector = embedder.embedPassage(sample) ?: return null
        cache[key] = Cached(sample, vector)
        return vector
    }

    /** 向量按 (id, 文本) 缓存：改过描述的模块自动重算。 */
    private fun vectorOf(meta: ModuleMeta): FloatArray? {
        val text = if (meta.embeddingText.isNotEmpty()) meta.embeddingText else meta.description
        cache[meta.id]?.let { if (it.text == text) return it.vector }
        val vector = embedder.embedPassage(text) ?: return null
        cache[meta.id] = Cached(text, vector)
        return vector
    }

    companion object {
        const val ID = "local_vector"
    }
}
