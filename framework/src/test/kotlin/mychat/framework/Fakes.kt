package mychat.framework

import mychat.framework.port.InputStoragePort
import mychat.framework.port.MessageTagPort

/**
 * 架构骨架的假实现（纯 JVM）：给两个 Port 接口提供内存实现，
 * 供 ArchitectureSkeletonTest 验证依赖倒置与压测行为，不碰真实数据库。
 */

/** A 侧假存储：内存记录 saveProcessing / updateActiveVersion 调用（带版本与 active 状态）。 */
class FakeInputStoragePort : InputStoragePort {
    data class Record(val messageId: String, val original: String, val processed: String, val version: Int, val isActive: Boolean)

    val records = mutableListOf<Record>()
    private val activeVersions = mutableMapOf<String, Int>()

    override fun saveProcessing(messageId: String, original: String, processed: String) {
        val version = stored(messageId).size + 1
        records += Record(messageId, original, processed, version, isActive = false)
    }

    override fun updateActiveVersion(messageId: String, version: Int) {
        activeVersions[messageId] = version
        for (i in records.indices) {
            val r = records[i]
            if (r.messageId == messageId) records[i] = r.copy(isActive = r.version == version)
        }
    }

    fun stored(messageId: String): List<Record> = records.filter { it.messageId == messageId }
    fun activeVersion(messageId: String): Int? = activeVersions[messageId]
}

/** M 侧假存储：内存记录打标签；tagIds 超过 999 时模拟 SQLite 报错。 */
class FakeMessageTagPort : MessageTagPort {
    data class Tagged(val messageId: String, val tagIds: List<String>, val primaryTagId: String)

    val tagged = mutableListOf<Tagged>()

    override fun insertTags(messageId: String, tagIds: List<String>, primaryTagId: String) {
        tagged += Tagged(messageId, tagIds, primaryTagId)
    }

    override fun getMessagesByTagIds(tagIds: List<String>): List<String> {
        if (tagIds.size > 999) {
            throw IllegalArgumentException("SQLITE_BUSY: tagIds 过多 (${tagIds.size})")
        }
        // 分批查询：每批最多 200 个 id，模拟 SQLite 侧分批取数
        val hits = mutableSetOf<String>()
        tagIds.chunked(200).forEach { batch ->
            tagged
                .filter { it.tagIds.any { t -> t in batch } }
                .forEach { hits += it.messageId }
        }
        return hits.toList()
    }
}
