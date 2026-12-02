package com.simplechat.app.memory

import com.simplechat.app.log.UsageLog
import com.simplechat.app.db.TagDao
import com.simplechat.app.db.TagEntity
import mychat.framework.embedding.TextEmbedder
import mychat.framework.memory.LayeredRecall
import mychat.framework.memory.ActivePool
import mychat.framework.memory.MemoryStore
import mychat.framework.memory.MemoryTurn
import mychat.framework.memory.Recall
import mychat.framework.memory.TagDecision
import mychat.framework.memory.TagPlan
import mychat.framework.memory.TagRecord
import mychat.framework.memory.TagStrength
import mychat.framework.memory.Tagger
import mychat.framework.memory.SubDecision
import java.nio.ByteBuffer
import java.util.UUID

/**
 * 标签记忆的门面：向量算好、决策交给框架、存取交给 DAO。
 *
 * 全流程 fail-open —— 记忆是为了让对话更连贯，不是为了在它坏掉时把对话拦住。
 *
 * **一轮一份快照**：检索与打标必须看同一份标签，否则本轮刚建的标签会立刻
 * 参与本轮的召回（那次命中的分数接近 1.0，会把回答带偏到自己的输入上）。
 */
/** IN 查询单批上限：SQLite 变量数受限，消息多时整批传参会炸。 */
private const val IN_BATCH_SIZE = 500

class TagMemoryService(
    private val embedder: TextEmbedder,
    private val tags: TagDao,
    private val enabled: () -> Boolean,
    private val links: com.simplechat.app.db.TagLinkDao? = null,
    private val messageTags: com.simplechat.app.db.MessageTagDao? = null,
    private val compressor: mychat.framework.memory.compress.Compressor? = null,
    private val extractor: mychat.framework.memory.TagNameExtractor =
        mychat.framework.memory.RegexTagNameExtractor,
) : MemoryStore {

    /** 一轮的记忆句柄；开关关闭、模型未就绪或算不出向量时为 null。 */
    override suspend fun begin(
        text: String,
        sessionStartedAt: Long,
        windowMessageIds: Set<String>,
    ): MemoryTurn? {
        val off = mychat.framework.memory.MemoryGate.offReason(
            enabled = enabled(),
            embedderReady = embedder.ready,
            hasModules = true,
        )
        if (off != null) {
            log("mem:off reason=" + off)
            return null
        }
        return runCatching {
            val query = embedder.embedQuery(text) ?: return null
            val snapshot = load()
            log("tag:snapshot_from_dao=[" + snapshot.joinToString(",") { it.id.take(8) } + "]")
            Turn(query, snapshot, text, sessionStartedAt, windowMessageIds)
        }.getOrNull()
    }

    inner class Turn(
        private val query: FloatArray,
        /** 本轮开始时加载的标签快照，**不含**本轮新建的。 */
        private val snapshot: List<TagRecord>,
        private val text: String,
        /** 当前会话创建时间；召回时用它判断标签是不是在本次会话里出现过。 */
        private val sessionStartedAt: Long,
        /**
         * 滑动窗口内消息的 id：这些轮的内容已经在请求历史里，召回时排除
         * 对应标签，避免同一段原文既在历史又在【回忆】里出现两遍。
         */
        private val windowMessageIds: Set<String> = emptySet(),
    ) : MemoryTurn {


        /** 检索：只在快照里找，且必须够像才注入。 */
        override suspend fun recallBlock(): String? = runCatching {
            if (snapshot.isEmpty()) {
                log("recall:miss best=0 threshold=" + fmt(Recall.MIN))
                return null
            }
            val now = System.currentTimeMillis()
            /*
             * 时间词优先：「刚才在做什么」没有话题词，向量召回必然落空。
             * 它问的是「最近发生了什么」，直接给最近两条；它也不受窗口去重限制
             * —— 用户问的「刚才」恰恰最可能就在窗口里，去重会把答案滤掉。
             */
            if (mychat.framework.memory.TimeWords.matches(text)) {
                val period = mychat.framework.memory.TimeWords.periodOf(text, now)
                val block = if (period != null) {
                    mychat.framework.memory.TimeWords.buildInPeriod(
                        snapshot, period[0], period[1], now,
                        summaryOf = { id -> snapshot.firstOrNull { it.id == id }?.summary },
                    )
                } else {
                    mychat.framework.memory.TimeWords.build(snapshot, now)
                }
                if (block != null) {
                    log("recall:time len=" + block.length)
                    return "【回忆】（背景资料，不是当前任务）\n" + block +
                        "\n（如果和当前问题无关，直接忽略）"
                }
            }
            // 窗口去重：这些轮的内容已在请求历史里，对应标签不参与召回
            val windowTagIds = if (windowMessageIds.isEmpty()) {
                emptySet()
            } else {
                runCatching { tags.tagIdsOf(windowMessageIds.toList()).orEmpty().toSet() }
                    .getOrDefault(emptySet())
            }
            val base = if (windowTagIds.isEmpty()) snapshot
                else snapshot.filterNot { it.id in windowTagIds }
            if (base.isEmpty()) {
                log("recall:miss reason=window_dedup")
                return null
            }
            // 直呼标签名：用户说出名字就是明确点名，被窗口去重滤掉的也放回来
            val named = LayeredRecall.exactMatch(text, snapshot)
            val recallable = if (named == null || base.any { it.id == named.id }) base
                else base + named
            val result = LayeredRecall.recall(
                text = text,
                query = query,
                tags = recallable,
                summaryOf = { id -> snapshot.firstOrNull { it.id == id }?.summary },
                log = { line -> log(line) },
                now = now,
                sessionStartedAt = sessionStartedAt,
            )
            when (result.reason) {
                LayeredRecall.MISS -> return null
                LayeredRecall.MENTION -> {
                    // 只记得名字：列出来让用户点名，不假装还记得细节
                    result.hits.forEach { recalledTagIds.add(it.tagId) }
                    val names = result.hits.joinToString(" / ") { "「" + it.tagName + "」" }
                    return "【回忆】（背景资料，不是当前任务）\n" +
                        "还提到过：" + names + "\n（要看哪个，说它的名字）"
                }
            }

            var hit = result.first ?: return null
            recalledTagIds.add(hit.tagId)
            /*
             * 原话要查库（suspend），而检索本身是纯函数 —— 摘要缺失时在这里补一次，
             * 只补命中的那一个标签，不扫全表。
             */
            if (hit.summary == null && hit.text == Recall.NO_DETAIL) {
                val lines = tags.recentUserContents(hit.tagId, MAX_RECALL_MESSAGES)
                    .take(MAX_RECALL_MESSAGES)
                    .map { it.take(EXCERPT) }
                if (lines.isNotEmpty()) {
                    val joined = lines.joinToString("\n---\n")
                    hit = hit.copy(text = joined, fallbackText = joined)
                }
            }
            if (result.reason == LayeredRecall.FUZZY && hit.depth != "name_only") {
                // 只有模糊命中才加强度：用户自己说出名字不该被算作「又想起来一次」
                val tag = snapshot.firstOrNull { it.id == hit.tagId }
                if (tag != null) {
                    val before = TagStrength.current(tag, now)
                    val boosted = TagStrength.boosted(tag, now)
                    persist(boosted, boosted.strength, TagStrength.depthOf(boosted.strength), now)
                    log(
                        "mem:boost tag=" + tag.id.take(8) + " from=" + fmt(before) +
                            " to=" + fmt(boosted.strength) + " reason=recall"
                    )
                }
            }
            log(
                "recall:hit tag=" + hit.tagId.take(8) + " reason=" + result.reason +
                    " score=" + fmt(hit.score) + " depth=" + hit.depth +
                    " len=" + hit.text.length
            )
            Recall.formatBlock(hit, relatedNames(hit.tagId))
        }.getOrElse { error ->
            log("recall:error " + error.javaClass.simpleName)
            null
        }

        /** 上一轮打上的标签：用来记「这轮话题是从哪个转过来的」。 */
        private var lastTagId: String? = null

        /** 上一轮 Input 的向量（VM 暂存）：突变检测用，下一轮打标时消费。 */
        private var lastInputVector: FloatArray? = null

        /** 本轮召回命中的标签 id：turnDecay 不衰减已召回的标签。 */
        private val recalledTagIds = mutableSetOf<String>()

        /** 本轮标签与上一轮不同 → 记一次共现。 */
        private suspend fun linkFromPrevious(tagId: String) {
            val dao = links ?: return
            val prev = lastTagId
            lastTagId = tagId
            if (prev == null || prev == tagId) return
            runCatching { dao.link(prev, tagId, System.currentTimeMillis()) }
                .onSuccess { log("link:add from=" + prev.take(8) + " to=" + tagId.take(8)) }
                .onFailure { log("link:fail " + it.javaClass.simpleName) }
        }

        /** 与某个标签共现最多的标签名（最多 5 个）。 */
        /**
         * 「相关内容」：按共现次数取，但**淡到 0.2 以下的不列**。
         *
         * 先取 id 再查强度，在 Kotlin 里按衰减后的值过筛 —— 落库的 strength
         * 只是上次写入时的快照，直接拿它比会用到过期数字。
         */
        private suspend fun relatedNames(tagId: String): List<String> {
            val dao = links ?: return emptyList()
            val ids = runCatching { dao.linksOf(tagId) }
                .getOrDefault(emptyList())
                .sortedWith(
                    compareByDescending<com.simplechat.app.db.TagLinkEntity> { it.coCount }
                        .thenByDescending { it.updatedAt }
                )
                .map { it.toTag }
                .filter { it != tagId }
                .distinct()
                .take(Recall.RELATED_MAX * 3)
            if (ids.isEmpty()) return emptyList()
            val now = System.currentTimeMillis()
            val rows = runCatching { ids.chunked(IN_BATCH_SIZE).flatMap { tags.nameStrengths(it) } }.getOrDefault(emptyList())
            val byId = rows.associateBy { it.id }
            val pairs = ids.mapNotNull { id ->
                byId[id]?.let { row ->
                    row.name to TagStrength.currentOf(
                        row.strength, row.lastDecayAt, row.readCount, now,
                    )
                }
            }
            return mychat.framework.memory.RelatedNames.filter(pairs).take(Recall.RELATED_MAX)
        }

        /** 打标：与检索用同一份快照，新建的标签本轮不参与召回。 */
        /** @return 打上的标签 id 列表（主标签在前）；没打上返回空列表。 */
        override suspend fun tag(messageId: String, userMessageId: String?, outputText: String?): List<String> {
            return runCatching {
                val subVec = outputText?.takeIf { it.isNotBlank() }?.let { embedder.embedQuery(it) }
                val now = System.currentTimeMillis()
                val plan = Tagger.plan(
                    text, outputText.orEmpty(), query, subVec, lastInputVector,
                    ActivePool.of(snapshot, now), extractor,
                )
                val tagIds = mutableListOf<String>()
                var decayCount = 0
                when (plan.main) {
                    is TagDecision.Assign -> {
                        val id = plan.main.tagId
                        writeMessageTag(messageId, id, now)
                        userMessageId?.let { writeMessageTag(it, id, now) }
                        tags.setMessageTag(messageId, id)
                        userMessageId?.let { tags.setMessageTag(it, id) }
                        log("tag:assign id=" + id + " score=" + fmt(plan.main.score))
                        moveCentroid(id, query)
                        rememberRecent(id, userMessageId ?: messageId, text)
                        tagIds.add(id)
                    }
                    is TagDecision.Create -> {
                        val id = UUID.randomUUID().toString()
                        tags.insert(TagEntity(id, plan.main.name.lowercase(), null, encode(query), now, now))
                        rememberRecent(id, userMessageId ?: messageId, text)
                        writeMessageTag(messageId, id, now)
                        userMessageId?.let { writeMessageTag(it, id, now) }
                        tags.setMessageTag(messageId, id)
                        userMessageId?.let { tags.setMessageTag(it, id) }
                        val score = if (plan.main.reason == "first") {
                            "none"
                        } else {
                            fmt(plan.main.score)
                        }
                        log(
                            "tag:new name=\"" + plan.main.name + "\" score=" + score +
                                " total=" + (snapshot.size + 1) +
                                (plan.main.reason?.let { " reason=" + it } ?: "")
                        )
                        tagIds.add(id)
                    }
                    is TagDecision.Skip -> {
                        clearMessageTag(messageId)
                        log("tag:skip score=" + fmt(plan.main.score) + " reason=" + plan.main.reason)
                    }
                    is TagDecision.LimitReached -> {
                        clearMessageTag(messageId)
                        log("tag:limit_reached total=" + snapshot.size)
                    }
                }
                val mainId = tagIds.firstOrNull()
                if (mainId != null) {
                    (plan.sub as? SubDecision.Link)?.takeIf { it.tagId != mainId }?.let { link ->
                        writeMessageTag(messageId, link.tagId, now)
                        userMessageId?.let { writeMessageTag(it, link.tagId, now) }
                        runCatching { links?.link(mainId, link.tagId, now) }
                            .onSuccess { log("sub:link main=" + mainId.take(8) + " sub=" + link.tagId.take(8)) }
                        tagIds.add(link.tagId)
                    }
                    // 话题突变：切断对上一轮标签的继承链；同话题才记共现
                    if (!plan.mutated) linkFromPrevious(mainId)
                    // 历史取代：话题切换且新标签强度 > 旧标签强度 × 1.5 → 旧标签 superseded
                    if (plan.mutated && lastTagId != null && lastTagId != mainId) {
                        checkSuperseded(lastTagId!!, mainId, now)
                    }
                    lastTagId = mainId
                }
                lastInputVector = query
                // 会话内按轮衰减：非主标签的活跃标签每轮乘 turnDecay
                val activeEntries = mutableListOf<String>()
                val supersededEntries = mutableListOf<String>()
                for (tag in snapshot) {
                    val currentStr = TagStrength.current(tag, now)
                    if (tag.status == "superseded") {
                        supersededEntries.add(tag.name + "(strength=" + fmt(currentStr) + ")")
                    } else if (tag.id != mainId && tag.id !in recalledTagIds) {
                        val decayed = currentStr * TagStrength.turnDecay(currentStr)
                        if (decayed < currentStr - 0.001f) {
                            tags.updateStrength(
                                id = tag.id,
                                strength = decayed,
                                readCount = tag.readCount,
                                lastReadAt = tag.lastReadAt,
                                lastDecayAt = now,
                                depth = TagStrength.depthOf(decayed),
                                now = now,
                            )
                            log("tag:turn_decay tag=" + tag.id.take(8) + " from=" + fmt(currentStr) + " to=" + fmt(decayed))
                            decayCount++
                        }
                        activeEntries.add(tag.name + "(strength=" + fmt(decayed) + ")")
                    } else {
                        activeEntries.add(tag.name + "(strength=" + fmt(currentStr) + ")")
                    }
                }
                // 新标签（Create）不在 snapshot 中，单独加入 active；Assign 的已在上面循环里加过
                if (mainId != null && plan.main is TagDecision.Create) {
                    val mainName = (plan.main as TagDecision.Create).name
                    activeEntries.add(mainName + "(strength=" + fmt(TagStrength.INITIAL) + ")")
                }
                log(
                    "tag:focus active=[" + activeEntries.joinToString(", ") + "] superseded=[" +
                        supersededEntries.joinToString(", ") + "]"
                )
                val decision = when (plan.main) {
                    is TagDecision.Assign -> "assign"
                    is TagDecision.Create -> "create"
                    is TagDecision.Skip -> "skip:" + plan.main.reason
                    is TagDecision.LimitReached -> "limit"
                }
                val updateLine = "tag:update decision=" + decision +
                    " ids=[" + tagIds.joinToString(",") { it.take(8) } + "]" +
                    " decayed=" + decayCount +
                    " total=" + (snapshot.size + if (plan.main is TagDecision.Create) 1 else 0)
                android.util.Log.d("MyChat/E2E", updateLine)
                log(updateLine)
                tagIds
            }.onFailure { error ->
                log("tag:error " + error.javaClass.simpleName)
            }.getOrDefault(emptyList())
        }
    }

    /** 写多对多关联；messageTags 为 null 时只写兼容列。 */
    private suspend fun writeMessageTag(messageId: String, tagId: String, now: Long) {
        messageTags?.insert(com.simplechat.app.db.MessageTagEntity(messageId, tagId, now))
    }

    /** 清除多对多关联；messageTags 为 null 时只清兼容列。 */
    private suspend fun clearMessageTag(messageId: String) {
        messageTags?.clearMessageTags(messageId)
        tags.setMessageTag(messageId, null)
    }

    /**
     * 历史取代：话题切换时，若新标签强度 > 旧标签强度 × 1.5，旧标记 superseded。
     * superseded 标签不参与模糊召回与提及召回，只在精确匹配时命中。
     */
    private suspend fun checkSuperseded(oldTagId: String, newTagId: String, now: Long) {
        val oldEntity = tags.byId(oldTagId) ?: return
        val newEntity = tags.byId(newTagId) ?: return
        if (oldEntity.status == "superseded") return
        val oldRecord = TagRecord(
            id = oldEntity.id, name = oldEntity.name, description = oldEntity.description,
            vector = decode(oldEntity.embedding) ?: return,
            strength = oldEntity.strength, readCount = oldEntity.readCount,
            lastReadAt = oldEntity.lastReadAt, lastDecayAt = oldEntity.lastDecayAt,
            mentions = mychat.framework.memory.Mentions.split(oldEntity.mentions),
            recent = mychat.framework.memory.RecentMemory.decode(oldEntity.recentMessages),
            lastSeenAt = oldEntity.lastSeenAt, status = oldEntity.status,
        )
        val newStrength = TagStrength.currentOf(newEntity.strength, newEntity.lastDecayAt, newEntity.readCount, now)
        if (TagStrength.shouldSupersede(oldRecord, newStrength, now)) {
            tags.setStatus(oldTagId, "superseded")
            log("tag:superseded old=" + oldTagId.take(8) + " new=" + newTagId.take(8))
        }
    }

    private suspend fun load(): List<TagRecord> = tags.all().mapNotNull { entity ->
        decode(entity.embedding)?.let { vector ->
            TagRecord(
                id = entity.id,
                name = entity.name,
                description = entity.description,
                vector = vector,
                strength = entity.strength,
                readCount = entity.readCount,
                lastReadAt = entity.lastReadAt,
                lastDecayAt = entity.lastDecayAt,
                mentions = mychat.framework.memory.Mentions.split(entity.mentions),
                recent = mychat.framework.memory.RecentMemory.decode(entity.recentMessages),
                lastSeenAt = entity.lastSeenAt,
                status = entity.status,
            )
        }
    }

    /**
     * 记下最近一条原文。
     *
     * 摘要天然滞后（刚聊的还在 L0，摘要停在上一版），跨会话召回时把这两条
     * 一起给出去，正好补上「摘要落后」的那一段。
     */
    private suspend fun rememberRecent(tagId: String, messageId: String, body: String) {
        val tag = tags.byId(tagId) ?: return
        val existing = mychat.framework.memory.RecentMemory.decode(tag.recentMessages)
        val now = System.currentTimeMillis()
        val next = mychat.framework.memory.RecentMemory.append(
            existing,
            mychat.framework.memory.RecentItem(
                id = messageId,
                text = body.take(EXCERPT),
                at = now,
            ),
        )
        tags.setRecent(tagId, mychat.framework.memory.RecentMemory.encode(next), now)
    }

    /**
     * 质心更新：把标签的向量往本轮输入挪一点（前 10 条）。
     *
     * 标签刚建时向量就是第一条消息，太窄；挪几次才接近话题中心。
     * 超过 10 条就停 —— 再挪会把宽泛标签变成「什么都像」，召回开始乱给。
     */
    private suspend fun moveCentroid(tagId: String, msgVector: FloatArray) {
        val tag = tags.byId(tagId) ?: return
        val current = decode(tag.embedding) ?: return
        val count = tag.msgCount
        val next = mychat.framework.memory.TagCentroid.updated(current, count, msgVector)
            ?: return
        tags.setEmbedding(tagId, encode(next), count + 1)
        log("tag:centroid id=" + tagId.take(8) + " count=" + (count + 1))
    }

    /** 启动时打前 5 个标签的强度/深度，用来判断衰减是否在跑。 */
    override suspend fun logTopTags() {
        if (!enabled()) return
        runCatching {
            val now = System.currentTimeMillis()
            tags.top(5).forEach { entity ->
                val record = TagRecord(
                    entity.id, entity.name, entity.description,
                    decode(entity.embedding) ?: return@forEach,
                    strength = entity.strength,
                    readCount = entity.readCount,
                    lastReadAt = entity.lastReadAt,
                    lastDecayAt = entity.lastDecayAt,
                )
                val current = TagStrength.current(record, now)
                log(
                    "mem:strength tag=" + entity.id.take(8) + " strength=" + fmt(current) +
                        " depth=" + TagStrength.depthOf(current) + " read=" + entity.readCount
                )
                if (entity.strength - current > 0.01f) {
                    log("mem:decay tag=" + entity.id.take(8) + " from=" + fmt(entity.strength) + " to=" + fmt(current))
                }
            }
        }.onFailure { error -> log("mem:error " + error.javaClass.simpleName) }
    }

    /** 老标签的衰减锚点补一次；返回修了几条（0 = 不用修）。 */
    override suspend fun fixMissingAnchors(now: Long): Int {
        val count = runCatching { tags.fixMissingDecayAnchor(now) }.getOrElse {
            log("mem:error " + it.javaClass.simpleName)
            return 0
        }
        if (count > 0) log("decay:anchor_fix count=" + count)
        return count
    }

    /**
     * 按 id 直接扣分：删除消息这类场景没有 Turn（不在某一次发送里）。
     * 失败只记日志 —— 记忆坏了不该让删除失败。
     */
    override suspend fun penalize(tagId: String?, amount: Float, reason: String) {
        if (tagId == null) return
        runCatching {
            val entity = tags.byId(tagId) ?: return
            val now = System.currentTimeMillis()
            val record = decode(entity.embedding)?.let { vector ->
                TagRecord(
                    id = entity.id,
                    name = entity.name,
                    description = entity.description,
                    vector = vector,
                    strength = entity.strength,
                    readCount = entity.readCount,
                    lastReadAt = entity.lastReadAt,
                    lastDecayAt = entity.lastDecayAt,
                )
            } ?: return
            // 规则只在 Kotlin 里算一次，SQL 只负责写入
            val next = TagStrength.penalized(record, now, amount)
            tags.setStrength(entity.id, next.strength, next.lastDecayAt)
            log(
                "mem:penalty tag=" + tagId.take(8) + " from=" + fmt(record.strength) +
                    " to=" + fmt(next.strength) + " amount=" + fmt(amount) + " reason=" + reason
            )
        }.onFailure { error -> log("mem:error " + error.javaClass.simpleName) }
    }

    /** 批量删除：按 id 查出涉及的标签（去重），每个扣一次。 */
    override suspend fun penalizeMessages(ids: Collection<String>, amount: Float, reason: String) {
        if (ids.isEmpty()) return
        runCatching {
            val tagIds = ids.toList().chunked(IN_BATCH_SIZE).flatMap { tags.tagIdsOf(it) }.distinct()
            for (tagId in tagIds) penalize(tagId, amount, reason)
        }.onFailure { error -> log("mem:error " + error.javaClass.simpleName) }
    }

    /** UI 列表页：全部标签的摘要（id/名称/强度/层级）。 */
    override suspend fun getAllTags(): List<mychat.framework.entity.TagSummary> {
        val now = System.currentTimeMillis()
        return runCatching { tags.all().map { entity ->
            mychat.framework.entity.TagSummary(
                id = entity.id,
                name = entity.name.replaceFirstChar { it.uppercaseChar() },
                strength = TagStrength.currentOf(entity.strength, entity.lastDecayAt, entity.readCount, now),
                level = entity.currentLevel,
            )
        } }.getOrElse { error ->
            log("mem:get_all_tags error " + error.javaClass.simpleName)
            emptyList()
        }
    }

    /** UI 设置页：手动把某标签压到 L4；压缩器没接上时只记日志。 */
    override suspend fun triggerCompression(tagId: String) {
        val c = compressor ?: run {
            log("compress:skip reason=no_compressor")
            return
        }
        runCatching { c.compress(tagId, 4) }.onFailure { error ->
            log("compress:fail tag=" + tagId.take(8) + " err=" + error.javaClass.simpleName)
        }
    }

    /** 仅调试包：清空标签库（tags / message_tags / tag_links 一并删）。 */
    override suspend fun deleteAllTags() {
        runCatching {
            tags.deleteAllTags()
            messageTags?.clearAllMessageTags()
            links?.clearAllLinks()
        }.onFailure { error ->
            log("mem:delete_all_tags error " + error.javaClass.simpleName)
        }
    }

    /**
     * 滑动窗口归档：把一整轮（user 原文 + 回复）归档为标签，返回标签名。
     *
     * 用于 10 轮滑动窗口 —— 轮被挤出窗口时立刻打标，不等强度衰减。
     * fail-open：失败返回 null（占位符不带名字），对话不受影响。
     */
    suspend fun archiveRound(messageId: String, userText: String, assistantText: String?): String? {
        if (userText.isBlank()) return null
        val turn = runCatching { begin(userText, System.currentTimeMillis()) }.getOrNull() ?: return null
        val tagIds = turn.tag(messageId, null, assistantText)
        val id = tagIds.firstOrNull() ?: return null
        return runCatching { tags.byId(id)?.name?.replaceFirstChar { it.uppercaseChar() } }.getOrNull()
    }

    /** 用当前强度与深度把一句标签落库。 */
    private suspend fun persist(tag: TagRecord, strength: Float, depth: String, now: Long) {
        tags.updateStrength(
            id = tag.id,
            strength = strength,
            readCount = tag.readCount,
            lastReadAt = tag.lastReadAt,
            lastDecayAt = tag.lastDecayAt,
            depth = depth,
            now = now,
        )
    }

    private fun log(line: String) {
        if (com.simplechat.app.BuildConfig.DEBUG) UsageLog.record(line)
    }

    private fun fmt(value: Float): String = String.format("%.2f", value)

    private fun encode(vector: FloatArray): ByteArray {
        val buffer = ByteBuffer.allocate(vector.size * 4)
        vector.forEach { buffer.putFloat(it) }
        return buffer.array()
    }

    private fun decode(bytes: ByteArray): FloatArray? {
        if (bytes.isEmpty() || bytes.size % 4 != 0) return null
        val buffer = ByteBuffer.wrap(bytes)
        return FloatArray(bytes.size / 4) { buffer.getFloat() }
    }

    private companion object {
        const val MAX_RECALL_MESSAGES = 2
        const val EXCERPT = 200
    }
}
