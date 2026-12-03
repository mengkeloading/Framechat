package com.simplechat.app.memory

// [FLESH]

import com.simplechat.app.db.TagDao
import com.simplechat.app.db.TagLinkDao
import mychat.framework.memory.TagEntry
import mychat.framework.memory.MemoryDirectory
import mychat.framework.memory.TagStrength

/**
 * 用 Room 实现记忆目录：标签 + 衰减后的强度 + 关联标签数（tag_links 两个方向合计）。
 *
 * 强度取衰减后的值，与召回同一套公式 —— 目录里「正在淡化」的判断才不会
 * 和召回时的取舍打架。
 */
class RoomMemoryDirectory(
    private val tags: TagDao,
    private val links: TagLinkDao,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : MemoryDirectory {

    override suspend fun list(limit: Int): List<TagEntry> {
        val now = clock()
        val degrees = linkedMapOf<String, Int>()
        runCatching {
            links.outDegrees().forEach { degrees.merge(it.tagId, it.links, Int::plus) }
            links.inDegrees().forEach { degrees.merge(it.tagId, it.links, Int::plus) }
        }
        return tags.all()
            .map { tag ->
                TagEntry(
                    id = tag.id,
                    name = tag.name,
                    strength = TagStrength.currentOf(tag.strength, tag.lastDecayAt, tag.readCount, now),
                    links = degrees[tag.id] ?: 0,
                )
            }
            .distinctBy { it.name.lowercase() }
            .sortedByDescending { it.strength }
            .take(limit)
    }
}
