package mychat.framework.entity

/**
 * M 侧标签摘要：UI 列表/设置页的展示形状（id/名称/强度/层级）。
 * 真实数据由 App 侧经 MemoryStore 实现填充；骨架阶段由 Fake 提供。
 */
data class TagSummary(
    val id: String,
    val name: String,
    val strength: Float,
    val level: Int, // L1-L4
)
