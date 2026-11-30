package mychat.framework.hook

/**
 * 「本轮用了哪个模块」的**推断** + 相似度取证。
 *
 * 模型自报的 `[[!USED:x]]` 不可靠（会复述提示里的占位符、会漏写），所以不再依赖它。
 * 在路由接入之前，用加载到的模块数量反推：
 * - 只加载了 1 个 → 就是它
 * - 加载了多个 → 无法判断，记 unknown（不要随便挑一个充数）
 *
 * **相似度取证**（B1）：可选注入 `similarity((query, moduleText) -> score)`。
 * 有它且加载了模块时，取各模块里的最高分写进 [Result.similarity]，`usedSource` 就能落成
 * `similarity` 档（`OutputReport` 的最高优先级证据）。纯函数、零 Android：
 * 框架不自带嵌入，相似度由调用方（App 的管家/嵌入）提供。
 */
class UsageInference(
    private val similarity: ((String, String) -> Float)? = null
) {

    data class Result(
        val used: String?,
        val reason: String,
        /** 相似度得分（各加载模块里的最高分）；未注入相似度或无模块时为 null。 */
        val similarity: Float? = null
    )

    companion object {
        const val REASON_SINGLE = "single"
        const val REASON_MULTIPLE = "multiple"
        const val REASON_NONE = "none"
    }

    /**
     * [query] 是当前轮的用户输入，[loaded] 是启用/加载到的模块 id。
     * 注入了 [similarity] 且有模块时，取各模块的最高相似度写进结果。
     */
    fun infer(loaded: Collection<String>, query: String = ""): Result {
        val used: String?
        val reason: String
        when {
            loaded.isEmpty() -> { used = null; reason = REASON_NONE }
            loaded.size == 1 -> { used = loaded.first(); reason = REASON_SINGLE }
            else -> { used = null; reason = REASON_MULTIPLE }
        }
        val score = similarity?.let { fn -> loaded.map { fn(query, it) }.maxOrNull() }
        return Result(used, reason, score)
    }
}
