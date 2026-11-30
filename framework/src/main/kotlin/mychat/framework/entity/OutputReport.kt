package mychat.framework.entity

/**
 * 一条助手回复的输出侧报告（`OUTPUT.md` §4.3 / B0）。
 *
 * 描述"这条回复被 B 侧怎么处理"：改写、格式、证据来源。它是**注解/报告**，
 * 不是渲染体——渲染在 `OUTPUT.md` §4，这里只留可解释的元数据。
 *
 * 边界（回扣既有文档）：
 * - **不落库**（`OUTPUT.md` §9）；B 侧无状态（`B-DESIGN.md` §10），跨轮由 A 侧管。
 * - `turnId` 来自 `HookSession.turnId`（`SESSION.md` §3.2）；未接线时为 null。
 * - B0 阶段只搭结构：`usedInferred`/`usedSource`/`usedScore` 取占位值，
 *   管家相似度取证（`similarity`）是后续步骤，未接入前恒为 `none`。
 */
data class OutputReport(
    val turnId: String? = null,
    /** ② 是否发生改写（B 钩子返回 Rewrite）。 */
    val rewritten: Boolean = false,
    /** 是否用了推断（管家相似度取证）。B0 恒 false。 */
    val usedInferred: Boolean = false,
    /**
     * 证据来源，取值固定四档：`similarity > inference > route > none`。
     * 按此优先级取最高一档；无证据时 `none`。B0 恒 `none`。
     */
    val usedSource: String = "none",
    /** 对应 `usedSource` 的分数（如相似度分值）；无则 null。B0 恒 null。 */
    val usedScore: Double? = null,
    /**
     * 本轮因参数残缺而回传 `{"INVALID_JSON": raw}` 的工具调用（`raw` 为原样参数）。
     * 非空即该轮发生过 `output:tool_error`（B0 工具契约）。
     */
    val toolErrors: List<String> = emptyList(),
) {
    companion object {
        /** `usedSource` 的合法取值，从高到低。断言与 UI 共用这一份。 */
        const val SOURCE_SIMILARITY = "similarity"
        const val SOURCE_INFERENCE = "inference"
        const val SOURCE_ROUTE = "route"
        const val SOURCE_NONE = "none"

        val VALID_SOURCES: Set<String> =
            setOf(SOURCE_SIMILARITY, SOURCE_INFERENCE, SOURCE_ROUTE, SOURCE_NONE)

        /** 多个来源候选时取最高优先级（`similarity` 最优先）。 */
        fun strongest(vararg sources: String?): String {
            val present = sources.filter { it in VALID_SOURCES }
            return present.firstOrNull { it == SOURCE_SIMILARITY }
                ?: present.firstOrNull { it == SOURCE_INFERENCE }
                ?: present.firstOrNull { it == SOURCE_ROUTE }
                ?: SOURCE_NONE
        }

        /**
         * B1：按相似度取证落 `usedSource`/`usedScore` 的构造入口。
         * 只要有相似度得分就落 `similarity` 档（最高优先级）并填入分数；否则回落 `none`。
         */
        fun forTurn(
            turnId: String?,
            rewritten: Boolean,
            similarityScore: Double? = null,
            toolErrors: List<String> = emptyList(),
        ): OutputReport = OutputReport(
            turnId = turnId,
            rewritten = rewritten,
            usedInferred = similarityScore != null,
            usedSource = strongest(if (similarityScore != null) SOURCE_SIMILARITY else null),
            usedScore = similarityScore,
            toolErrors = toolErrors,
        )
    }
}
