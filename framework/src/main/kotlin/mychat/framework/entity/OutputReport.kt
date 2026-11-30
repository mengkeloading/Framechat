package mychat.framework.entity

/**
 * 一条助手回复的输出侧报告（`OUTPUT.md` §4.3 / B0-B6）。
 *
 * 描述"这条回复被 B 侧怎么处理"：改写、格式、证据来源。它是**注解/报告**，
 * 不是渲染体——渲染在 `OUTPUT.md` §4，这里只留可解释的元数据。
 *
 * 边界（回扣既有文档）：
 * - **不落库**（`OUTPUT.md` §9）；B 侧无状态（`B-DESIGN.md` §10），跨轮由 A 侧管。
 * - `turnId` 来自 `HookSession.turnId`（`SESSION.md` §3.2）；未接线时为 null。
 * - 拿不到的数据保持默认（null / 空），**不编**——UI 显示"未记录"（§4.3 可靠性底线）。
 */
data class OutputReport(
    val turnId: String? = null,
    /** ② 是否发生改写（B 钩子返回 Rewrite）。 */
    val rewritten: Boolean = false,
    /** 推断出的"这条实际用了哪个模块"（null = 未记录）。UsageInference 优先，回退 route.selected。 */
    val usedInferred: String? = null,
    /** 证据来源，取值固定四档：`similarity > inference > route > none`。 */
    val usedSource: String = "none",
    /** 对应 `usedSource` 的分数（如相似度分值）；无则 null。 */
    val usedScore: Double? = null,
    /** ② 是哪个模块改写的；无法归属 / 未改写时为 null。 */
    val rewriteModule: String? = null,
    /** ④ 缺失的 required 标记（按模块）；空 = 满足。 */
    val formatMissing: List<String> = emptyList(),
    /** ③ 模型自称用了什么（`[[!USED]]`，仅记录，不采信）。 */
    val usedDeclared: List<String> = emptyList(),
    /** 本轮因参数残缺而回传 `{"INVALID_JSON": raw}` 的工具调用（B0 工具契约）。 */
    val toolErrors: List<String> = emptyList(),
    /** 输出侧唯一提示（`OUTPUT.md` §4.2，`NoticePriority.highestOutput` 取最高一条）；null = 不显示。 */
    val notice: mychat.framework.entity.Notice? = null,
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
         * 按相似度取证落 `usedSource`/`usedScore` 的构造入口（B1）；
         * B6 起扩展为可带完整四行字段的构造：
         * - `usedSource` 显式给（如最强档）时用它，否则由 [similarityScore] 推 `similarity`/`none`；
         * - [usedInferred]/[rewriteModule]/[formatMissing]/[usedDeclared] 拿不到就留默认（不编）。
         */
        fun forTurn(
            turnId: String?,
            rewritten: Boolean,
            similarityScore: Double? = null,
            toolErrors: List<String> = emptyList(),
            usedInferred: String? = null,
            rewriteModule: String? = null,
            formatMissing: List<String> = emptyList(),
            usedDeclared: List<String> = emptyList(),
            usedSource: String? = null,
            notice: Notice? = null,
        ): OutputReport = OutputReport(
            turnId = turnId,
            rewritten = rewritten,
            usedInferred = usedInferred,
            usedSource = usedSource ?: strongest(if (similarityScore != null) SOURCE_SIMILARITY else null),
            usedScore = similarityScore,
            rewriteModule = rewriteModule,
            formatMissing = formatMissing,
            usedDeclared = usedDeclared,
            toolErrors = toolErrors,
            notice = notice,
        )
    }
}
