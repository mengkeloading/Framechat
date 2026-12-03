package com.simplechat.app.memory

// [FLESH]

import com.simplechat.app.db.MessageInputProcessingDao
import com.simplechat.app.db.MessageInputProcessingEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import mychat.framework.port.InputStoragePort

/**
 * [InputStoragePort] 的 Room 实现：message_input_processing 表。
 *
 * 端口方法非 suspend、DAO 写入是 suspend —— 适配器自建 IO scope 异步落库，
 * 调用方（VM）线程不阻塞。明细是增强数据，写失败不回传、不影响主流程。
 */
class InputStorageRoom(
    private val dao: MessageInputProcessingDao,
) : InputStoragePort {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun saveProcessing(messageId: String, original: String, processed: String) {
        scope.launch {
            val version = (dao.allOf(messageId).maxOfOrNull { it.version } ?: 0) + 1
            dao.insertActive(
                MessageInputProcessingEntity(
                    messageId = messageId,
                    version = version,
                    originalText = original,
                    processedText = processed,
                    processedAt = System.currentTimeMillis(),
                    isActive = true,
                ),
            )
        }
    }

    override fun updateActiveVersion(messageId: String, version: Int) {
        scope.launch {
            if (version <= 0) {
                // 撤回：当前生效版本作废，历史版本保留在库里
                dao.deactivate(messageId)
            } else {
                dao.activateVersion(messageId, version)
            }
        }
    }
}
