package com.simplechat.app.hook

import com.simplechat.app.data.SettingsStore
import com.simplechat.app.net.ChatApi
import com.simplechat.app.net.ModelInfo
import com.simplechat.app.net.OutMessageDto
import com.simplechat.app.net.MessageContent
import kotlinx.coroutines.flow.first
import mychat.framework.butler.ModuleMeta
import mychat.framework.butler.OnlineSkillSelector
import mychat.framework.butler.RouteResult

/**
 * 在线选技能的落地点：框架只定义 [OnlineSkillSelector] 形状，
 * 网络在这里发生（[ChatApi] 的流式通道，收集到 Done 为止）。
 *
 * 单核与双核共用这段收集逻辑，差别只在 modelId 怎么来：
 * 单核 = 当前模型；双核 = 快模型端点（暂无独立配置时退化为当前模型）。
 */
class OnlineRouterSelector(
    private val chatApi: ChatApi,
    private val settingsStore: SettingsStore,
    private val modelIdOf: suspend () -> String,
) : OnlineSkillSelector {

    override suspend fun select(query: String, modules: List<ModuleMeta>): RouteResult? {
        if (modules.isEmpty()) return RouteResult(emptyList(), "empty")
        val stored = settingsStore.flow.first()
        if (stored.apiKey.isBlank()) return null

        val ids = modules.map { it.id }
        val catalog = ids.joinToString("、") { it }
        val prompt = "从下面这些技能里选出本轮该启用的（可多选，也可都不选）：\n" +
            catalog + "\n\n" +
            "用户这句话：" + query.trim() + "\n" +
            "只输出 JSON：{\"skills\": [\"技能id\", ...]}。没有合适的就输出 {\"skills\": []}。"

        val text = StringBuilder()
        var failed = false
        chatApi.streamChat(
            baseUrl = stored.baseUrl,
            apiKey = stored.apiKey,
            model = ModelInfo(id = modelIdOf()),
            messages = listOf(
                OutMessageDto(role = "user", content = MessageContent.text(prompt)),
            ),
            thinkingEnabled = false,
        ).collect { event ->
            when (event) {
                is com.simplechat.app.net.StreamEvent.Content -> text.append(event.text)
                com.simplechat.app.net.StreamEvent.Done -> Unit
                is com.simplechat.app.net.StreamEvent.Error -> failed = true
                else -> Unit
            }
        }
        if (failed || text.length > 2000) return null

        val picked = readSkills(text.toString(), ids) ?: return null
        return RouteResult(picked, if (picked.isEmpty()) "below_min" else "hit")
    }

    companion object {
        private val ARRAY = Regex("(?s)\\{\"skills\"\\s*:\\s*\\[([^]]*)\\]")

        /** 从模型输出里读 skills 数组；读不出（没按格式答）返回 null。 */
        fun readSkills(raw: String, valid: List<String>): List<String>? {
            val m = ARRAY.find(raw) ?: return null
            val ids = m.groupValues[1]
                .split(',')
                .map { it.trim().trim('"') }
                .filter { it.isNotEmpty() }
            val known = ids.filter { it in valid }
            return known.take(5).ifEmpty { null }
        }
    }
}
