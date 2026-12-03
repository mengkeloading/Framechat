package mychat.framework.profile

// 纯函数：用户事实提取与画像合并。规则确定性，不依赖模型。

/**
 * 从用户消息里提「我是谁 / 在学什么 / 放弃什么」，合并进角色卡。
 *
 * 为什么用规则而不是模型：这些是**事实陈述**，用户对错有唯一答案；
 * 模型提取会引入幻觉与轮次成本，规则提取零成本且可单测。
 */
object ProfileExtractor {

    data class Fact(val kind: String, val value: String)

    private val ROLE = Regex("我(?:是|的职业是|的身份是)\\s*([\u4e00-\u9fa5A-Za-z0-9]{2,12})")
    private val LEARN = Regex("(?:在学|在练|主攻|转做|转行到|转行)\\s*([\u4e00-\u9fa5A-Za-z0-9.+#-]{2,20})")
    private val DROP = Regex("(?:放弃|不搞|不用|不再用|戒了)\\s*([\u4e00-\u9fa5A-Za-z0-9.+#-]{2,20})")

    fun extract(text: String): List<Fact> {
        val facts = mutableListOf<Fact>()
        ROLE.findAll(text).forEach { facts += Fact("role", it.groupValues[1]) }
        LEARN.findAll(text).forEach { facts += Fact("learn", it.groupValues[1]) }
        DROP.findAll(text).forEach { facts += Fact("drop", it.groupValues[1]) }
        return facts
    }

    /** 合并事实进画像；role 后写覆盖先写，learn 去重，drop 按包含关系移除。 */
    fun apply(profile: UserProfile, facts: List<Fact>): UserProfile {
        var next = profile
        facts.forEach { fact ->
            when (fact.kind) {
                "role" -> next = next.copy(role = fact.value)
                "learn" -> if (fact.value !in next.tech) next = next.copy(tech = next.tech + fact.value)
                "drop" -> next = next.copy(tech = next.tech.filterNot { it.contains(fact.value, ignoreCase = true) })
            }
        }
        return next
    }
}
