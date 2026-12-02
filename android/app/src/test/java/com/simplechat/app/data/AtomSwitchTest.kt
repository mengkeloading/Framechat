package com.simplechat.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * ⚛ 面板三项的数据通路。
 *
 * 测的是 SettingsStore 这一层：Compose 的开关只是把点击转成这里的调用，
 * 所以「开关拨了状态变没变」等价于「这几条写入是否落到 flow 上」。
 */
@RunWith(RobolectricTestRunner::class)
@Ignore("Robolectric 与 targetSdk 37 不兼容，CI 运行时失败；待修复后恢复")
class AtomSwitchTest {

    private fun store() = SettingsStore(ApplicationProvider.getApplicationContext<Context>())

    @Before
    fun reset() = kotlinx.coroutines.runBlocking {
        val s = store()
        s.setMemoryEnabled(true)
        s.setReasoningLevel("OFF")
        s.setWebSearch(false, s.flow.first().activeApiProfileId, "reset")
    }

    /** ① 智能搜索 → webSearch */
    @Test
    fun webSearchSwitchWritesFlag() = runTest {
        val store = store()
        val profile = store.flow.first().activeApiProfileId
        assertFalse(store.flow.first().webSearch)

        store.setWebSearch(true, profile, "w1")
        assertTrue("打开后应读到 true", store.flow.first().webSearch)

        store.setWebSearch(false, profile, "w2")
        assertFalse("关掉后应读到 false", store.flow.first().webSearch)
    }

    /** ② 思考档位 → reasoningLevelId */
    @Test
    fun thinkingLevelWritesLevel() = runTest {
        val store = store()
        assertEquals("OFF", store.flow.first().reasoningLevelId)

        store.setReasoningLevel("HIGH")
        assertEquals("HIGH", store.flow.first().reasoningLevelId)

        store.setReasoningLevel("OFF")
        assertEquals("OFF", store.flow.first().reasoningLevelId)
    }

    /** ④ 标签记忆 → memoryEnabled */
    @Test
    fun memorySwitchTogglesFlag() = runTest {
        val store = store()
        assertEquals(true, store.memoryEnabled())

        store.setMemoryEnabled(false)
        assertEquals(false, store.memoryEnabled())

        store.setMemoryEnabled(true)
        assertEquals(true, store.memoryEnabled())
    }
}
