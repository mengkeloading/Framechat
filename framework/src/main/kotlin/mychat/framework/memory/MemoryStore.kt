package mychat.framework.memory

// [SKELETON]

import mychat.framework.entity.TagSummary

/**
 * 标签记忆的门面接口。
 *
 * 存在的理由不是"抽象"，而是让 Android 侧（ViewModel）只依赖框架定义的形状，
 * 不依赖 Room / ONNX / DataStore 这些实现细节。实现放在宿主侧（`TagMemoryService`），
 * 框架不知道它怎么存。
 *
 * 全流程 fail-open：[begin] 返回 null 表示这一轮没有记忆参与（开关关闭、向量模型
 * 未就绪、算不出向量），调用方必须能照常发请求。
 *
 * 积木法则：接口即插槽，方法签名冻结；替换实现只动宿主侧装配点。
 */
interface MemoryStore {

    /**
     * 开一轮记忆句柄：算查询向量、取标签快照。
     *
     * 检索与打标必须看**同一份**快照，否则本轮刚建的标签会立刻参与本轮召回
     * （那次命中的分数接近 1.0，会把回答带偏到自己的输入上）。
     *
     * [windowMessageIds] 是当前会话滑动窗口内消息的 id 集合：这些轮的内容本来
     * 就在请求历史里，召回时要把对应的标签排除掉，避免同一段原文注入两遍。
     */
    suspend fun begin(
        text: String,
        sessionStartedAt: Long = 0,
        windowMessageIds: Set<String> = emptySet(),
    ): MemoryTurn?

    /** 调试：把当前标签按强度打一遍日志。 */
    suspend fun logTopTags()

    /** 启动时补锚点：早期数据没有 `lastDecayAt`，缺锚点就无法计算衰减。返回修正条数。 */
    suspend fun fixMissingAnchors(now: Long): Int

    suspend fun penalize(tagId: String?, amount: Float, reason: String)

    suspend fun penalizeMessages(ids: Collection<String>, amount: Float, reason: String)

    /** UI 列表页：全部标签的摘要（id/名称/强度/层级）。 */
    suspend fun getAllTags(): List<TagSummary>

    /** UI 设置页：手动触发某标签的 L0→L4 压缩。 */
    suspend fun triggerCompression(tagId: String)

    /** 仅调试包用：清空全部标签（tags / message_tags / tag_links 一并删）。 */
    suspend fun deleteAllTags()
}

/**
 * 一轮的记忆句柄。
 *
 * 拆成独立接口是因为生命周期不同：它在 `send()` 里创建，一直活到流式回复收尾，
 * 只有那时才打标。状态（查询向量、快照、会话时间）全在实现里，接口只暴露动作。
 */
interface MemoryTurn {

    /** 检索并格式化注入块；没有够像的标签时返回 null。命中会提升强度。 */
    suspend fun recallBlock(): String?

    /**
     * 给回复打标：新建或归入已有标签，返回所有打上的标签 id 列表（主标签在前）。
     *
     * [outputText] 是清洗后的回复正文（调用方先过死内容净化），用于副标签提取；
     * 为空表示本轮只有输入没有输出（如中断的流）。
     */
    suspend fun tag(messageId: String, userMessageId: String? = null, outputText: String? = null): List<String>
}
