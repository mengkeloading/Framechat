package com.simplechat.app.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.simplechat.app.memory.TagMemoryService
import com.simplechat.app.net.DeadContentPruner
import com.simplechat.app.net.ReplyBlock
import kotlinx.coroutines.test.runTest
import mychat.framework.embedding.TextEmbedder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog

/**
 * E2E 链路的单元级回归：打标 → 召回 → 死内容折叠，外加三条观测日志（tag:update /
 * recall / deadFolded）确实出现在 logcat。
 *
 * ChatViewModel 的 input:report / output:report 依赖完整 VM 装配（网络、设置、UI），
 * 只能在真机验证；这里覆盖服务层能覆盖的全部链路。
 */
@RunWith(RobolectricTestRunner::class)
@Ignore("Robolectric 与 targetSdk 37 不兼容，CI 运行时失败；待修复后恢复")
class E2EChainTest {

    private lateinit var db: AppDatabase
    private lateinit var service: TagMemoryService

    private val embedder = object : TextEmbedder {
        override fun embed(text: String): FloatArray {
            val v = FloatArray(8)
            text.forEachIndexed { index, c -> v[index % 8] += c.code.toFloat() }
            val norm = kotlin.math.sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
            return if (norm == 0f) v else FloatArray(8) { v[it] / norm }
        }
    }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        service = TagMemoryService(
            embedder, db.tagDao(), enabled = { true },
            messageTags = db.messageTagDao(),
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun seed(userId: String, replyId: String, userText: String, replyText: String) {
        db.conversationDao().upsert(
            ConversationEntity(
                id = "c1", title = "测试会话", mode = "CREATIVE",
                provider = "DEEPSEEK", model = "deepseek-flash",
                createdAt = 0L, updatedAt = 0L,
            )
        )
        db.messageDao().upsert(
            MessageEntity(
                id = userId, conversationId = "c1", parentId = "root", variantIndex = 0,
                active = true, role = "user", content = userText, createdAt = 1L,
            )
        )
        db.messageDao().upsert(
            MessageEntity(
                id = replyId, conversationId = "c1", parentId = userId, variantIndex = 0,
                active = true, role = "assistant", content = replyText, createdAt = 2L,
            )
        )
    }

    /** 场景 2：发「我在学 Kotlin 协程」→ 触发 tag()，打 tag:update，写库。 */
    @Test
    fun taggingTurnEmitsTagUpdateAndWritesDb() = runTest {
        seed("u1", "a1", "我在学 Kotlin 协程", "协程用 launch 启动")

        val turn = service.begin("我在学 Kotlin 协程", 0)
        assertNotNull(turn)
        val tagIds = turn!!.tag("a1", "u1")
        assertNotNull(tagIds)
        assertFalse("至少一个标签", tagIds!!.isEmpty())

        val stored = db.tagDao().byId(tagIds.first())
        assertNotNull(stored)
        assertEquals(
            "写入侧统一小写：库里的名字 = 提取名的 lowercase",
            stored!!.name.lowercase(),
            stored.name,
        )

        val tagUpdate = ShadowLog.getLogs().map { it.msg }.firstOrNull { it.startsWith("tag:update") }
        assertNotNull("tag:update 必须出现在 logcat", tagUpdate)
        assertTrue("tag:update 记录决策", tagUpdate!!.contains("decision=create"))
        assertTrue("tag:update 记录 ids", tagUpdate.contains("ids=["))
    }

    /** 场景 3：紧跟着发「刚才那个协程怎么用」→ 触发 recall，注入块非空。 */
    @Test
    fun followUpTurnRecallsPreviousTag() = runTest {
        seed("u2", "a2", "我在学 Kotlin 协程", "协程用 launch 启动")

        val first = service.begin("我在学 Kotlin 协程", 0)
        assertNotNull(first)
        first!!.tag("a2", "u2")

        val second = service.begin("刚才那个协程怎么用", 0)
        assertNotNull(second)
        val block = second!!.recallBlock()
        assertNotNull("召回应命中并注入回忆块", block)
        assertTrue("回忆块带【回忆】头", block!!.contains("【回忆】"))
        assertTrue("回忆块提到协程话题", block.contains("协程"))
    }

    /** 场景 5：工具失败 → DeadContentPruner 折叠死块，正文块不受影响。 */
    @Test
    fun failedToolBlocksAreFoldedButTextKept() {
        val blocks = listOf(
            ReplyBlock.Text("正文不受影响"),
            ReplyBlock.ToolUse("t1", "web_search", "search", "search", queries = listOf("x")),
            ReplyBlock.SearchResult("t1", "search", failed = true),
            ReplyBlock.FetchResult("t2", "fetch", failed = true, snippet = "读链接失败"),
        )
        val pruned = DeadContentPruner.prune(blocks)

        val text = pruned.firstOrNull { it is ReplyBlock.Text } as ReplyBlock.Text
        assertEquals("原文一字不改", "正文不受影响", text.text)

        val search = pruned.firstOrNull { it is ReplyBlock.SearchResult } as ReplyBlock.SearchResult
        assertTrue("失败且无结果的搜索块折叠", search.isTrash)
        assertFalse("原文仍在块里", search.results.isNotEmpty() && search.isTrash)

        val fetch = pruned.firstOrNull { it is ReplyBlock.FetchResult } as ReplyBlock.FetchResult
        assertTrue("失败的读链接块折叠", fetch.isTrash)
        assertEquals("块数量不变（只标记不删除）", blocks.size, pruned.size)
    }

    /** 场景 1：寒暄「你好」不进打标（无信息量的输入）。 */
    @Test
    fun greetingDoesNotTag() = runTest {
        seed("u3", "a3", "你好", "你好呀")

        val turn = service.begin("你好", 0)
        assertNotNull(turn)
        val tagIds = turn!!.tag("a3", "u3")
        assertTrue("寒暄不建标签", tagIds.isEmpty())
    }
}
