package mychat.framework.core

import mychat.framework.hook.Message

/** 工具结果因参数残缺回传 `{"INVALID_JSON": raw}` 的前缀（B19 判定依据）。 */
private const val INVALID_JSON_PREFIX = """{"INVALID_JSON":"""

/**
 * B 侧骨架：工具调用 + 参数残缺错误标记。
 * 依赖倒置 —— 只持 [ToolRunner] 接口，真实执行由 App 侧注入；测试注入 Fake。
 */
class ToolCallHandler(private val tools: ToolRunner) {

    /** 执行一次工具调用；结果以 INVALID_JSON 开头时标记 isError（B19）。 */
    fun executeToolWithErrorHandling(callId: String, name: String, argsJson: String): Message {
        val result = tools.execute(name, argsJson)
        return Message("tool", result, callId, isError = result.startsWith(INVALID_JSON_PREFIX))
    }
}
