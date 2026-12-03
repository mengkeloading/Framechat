package mychat.framework.port

// [SKELETON]

/**
 * A 侧输入处理明细的存储端口（依赖倒置）。
 * 真实落库由 App 侧（Room）实现；framework 只持接口，测试注入 Fake。
 */
interface InputStoragePort {
    /** 记录一次输入处理：原文 → 处理后文本。 */
    fun saveProcessing(messageId: String, original: String, processed: String)

    /** 标记该消息当前生效的版本号（撤回时递增、折叠展示用）。 */
    fun updateActiveVersion(messageId: String, version: Int)
}
