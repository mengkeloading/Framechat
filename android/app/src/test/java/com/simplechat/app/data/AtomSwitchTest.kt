package com.simplechat.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** ⚛ 面板的两个开关：模块启用状态与标签记忆。 */
@RunWith(RobolectricTestRunner::class)
class AtomSwitchTest {

    private fun store() = SettingsStore(ApplicationProvider.getApplicationContext<Context>())

    /** DataStore 是进程级单例：先清成默认状态，避免用例互相影响。 */
    @Before
    fun reset() = kotlinx.coroutines.runBlocking {
        store().setModuleEnabled("deep_think", false)
        store().setMemoryEnabled(true)
    }

    @Test
    fun thinkingSwitchTogglesModule() = runTest {
        val store = store()
        store.setModuleEnabled("deep_think", true)
        assertTrue("deep_think 应被打开", store.flow.first().enabledModules.contains("deep_think"))

        store.setModuleEnabled("deep_think", false)
        assertEquals(
            "关掉后应移出集合",
            false,
            store.flow.first().enabledModules.contains("deep_think"),
        )
    }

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
