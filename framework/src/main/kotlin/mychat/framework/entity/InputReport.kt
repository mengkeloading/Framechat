package mychat.framework.entity

/**
 * A 侧处理报告：不落库（与 OutputReport 同模式），UI 二级展开读内存实例。
 * 重启后明细显示「未记录」。
 */
data class InputReport(
    val turnId: String,
    val sections: List<Section>,
    val suppressed: Boolean,
) {
    data class Section(val name: String, val text: String)
}
