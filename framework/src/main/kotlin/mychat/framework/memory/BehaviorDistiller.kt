package mychat.framework.memory

/**
 * 行为蒸馏：把用户原话提炼成候选标签名（未来由模型实现）。
 *
 * 返回 null 表示没提炼出来，[Tagger] 退回 [TagNameSanitizer] 的规则兜底；
 * 返回非空列表时按空白过滤后空格拼接，再走 [TagNameSanitizer.fit] 截断。
 */
interface BehaviorDistiller {
    fun distill(text: String): List<String>?
}

/** 空实现：模型蒸馏未接入前恒返回 null，全部走规则兜底。 */
object NoopBehaviorDistiller : BehaviorDistiller {
    override fun distill(text: String): List<String>? = null
}
