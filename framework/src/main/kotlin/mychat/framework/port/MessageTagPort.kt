package mychat.framework.port

// [SKELETON]

/**
 * M 侧消息-标签多对多的存储端口（依赖倒置）。
 * 真实落库由 App 侧（Room 中间表）实现；framework 只持接口，测试注入 Fake。
 */
interface MessageTagPort {
    /** 给一条消息打标签（批量插入中间表，primaryTagId 为主标签）。 */
    fun insertTags(messageId: String, tagIds: List<String>, primaryTagId: String)

    /** 按标签 id 集合反查消息 id 列表（多对多查询入口）。 */
    fun getMessagesByTagIds(tagIds: List<String>): List<String>
}
