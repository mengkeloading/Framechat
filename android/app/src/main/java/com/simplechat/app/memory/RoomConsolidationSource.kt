package com.simplechat.app.memory

// [FLESH]

import com.simplechat.app.data.SettingsStore
import com.simplechat.app.db.TagDao
import mychat.framework.memory.consolidate.CompressibleTag
import mychat.framework.memory.consolidate.ConsolidateSettings
import mychat.framework.memory.consolidate.ConsolidationSource

/** 可压缩的标签：currentLevel < 4 的那些。 */
class RoomConsolidationSource(private val tags: TagDao) : ConsolidationSource {

    override suspend fun compressible(): List<CompressibleTag> {
        val stats = tags.messageCounts().associate { it.tagId to it }
        return tags.allCompressible().map { tag ->
            CompressibleTag(
                id = tag.id,
                strength = tag.strength,
                readCount = tag.readCount,
                lastDecayAt = tag.lastDecayAt,
                currentLevel = tag.currentLevel,
                lastSeenAt = tag.lastSeenAt,
                createdAt = tag.createdAt,
                lastCompressedAt = tag.lastCompressedAt,
                messageCount = stats[tag.id]?.count ?: 0,
                totalChars = stats[tag.id]?.chars ?: 0,
            )
        }
    }
}

/** 上次整理时间存在 DataStore 里，跟其它设置一样。 */
class DataStoreConsolidateSettings(
    private val store: SettingsStore,
) : ConsolidateSettings {
    override suspend fun lastConsolidateAt(): Long = store.lastConsolidateAt()
    override suspend fun setLastConsolidateAt(t: Long) = store.setLastConsolidateAt(t)
}
