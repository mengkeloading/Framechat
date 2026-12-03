package com.simplechat.app.memory

// [FLESH]

import com.simplechat.app.data.SettingsStore
import kotlinx.coroutines.flow.first
import mychat.framework.butler.ButlerManager
import mychat.framework.memory.IntentProvider

/**
 * IntentProvider 的 Android 实现：从设置取当前管家 id，调管家 classify。
 *
 * 打标门禁用：闲聊轮（无英文技术词/生活实体）不建标签，避免目录被寒暄塞满。
 * classify 是纯规则/轻模型调用，同步；设置读取走 flow.first()。
 */
class ButlerIntentProvider(
    private val butlerManager: ButlerManager,
    private val settingsStore: SettingsStore,
) : IntentProvider {
    override suspend fun intentOf(text: String): String? {
        // flow.first() 是 suspend，runCatching 的 lambda 不是 —— 只能显式 try/catch
        val butlerId = try {
            settingsStore.flow.first().butlerId
        } catch (t: Throwable) {
            "semantic"
        }
        return try {
            butlerManager.current(butlerId).classify(text)
        } catch (t: Throwable) {
            null
        }
    }
}
