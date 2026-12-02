package com.simplechat.app.ui.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import com.simplechat.app.BuildConfig

/**
 * 极简聊天页：只读 ChatViewModel 的公开状态，渲染消息流 + 输入栏。
 * 旧 ChatScreen 的壁纸 / 语音 / 搜索 / 多选等能力暂不接入。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MinimalChatScreen(
    vm: ChatViewModel,
    onOpenDrawer: () -> Unit = {},
    onConfigureApi: () -> Unit = {},
    onConfigureImageApi: () -> Unit = {},
    onNewConversation: () -> Unit = {},
    constrainContentWidth: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val inputState = remember { TextFieldState() }
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(vm.conversationTitle()) },
                actions = {
                    IconButton(onClick = onNewConversation) {
                        Icon(imageVector = Icons.Filled.Add, contentDescription = "新对话")
                    }
                    IconButton(onClick = onOpenDrawer) {
                        Icon(imageVector = Icons.Filled.Menu, contentDescription = "菜单")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (BuildConfig.DEBUG) {
                DebugStatusBar(
                    debugTurn = vm.debugTurn,
                    butlerMode = vm.butlerMode,
                    tags = vm.tags,
                    onClearTags = { vm.clearTagLibrary() },
                )
            }
            // 列表 / 空状态必须 weight(1f)：否则 fillMaxSize 吞掉全部高度，
            // 把输入栏挤出屏幕（真机表现为「聊天页没有输入框」）。
            if (vm.messages.isEmpty()) {
                EmptyState(modifier = Modifier.weight(1f))
            } else {
                MinimalMessageList(
                    messages = vm.messages,
                    debugTurn = vm.debugTurn,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
            }
            MinimalInputBar(
                textFieldState = inputState,
                isStreaming = vm.isStreaming,
                skills = vm.skeletonSkills,
                models = vm.skeletonModels,
                reasoningLevels = vm.skeletonReasoningLevels,
                butlerMode = vm.butlerMode,
                onButlerModeChange = { vm.setButlerMode(it) },
                onSend = {
                    val text = inputState.text.toString()
                    if (text.isNotBlank()) {
                        vm.send(text)
                        inputState.setTextAndPlaceCursorAtEnd("")
                    }
                },
                onStop = { vm.stop() },
            )
        }
    }
}

/** 管家模式 id → 展示名（MinimalInputBar 共用同一映射）。 */
internal fun butlerModeName(mode: String): String = when (mode) {
    "regex" -> "极速"
    "local_vector" -> "智能"
    "online_single" -> "单核"
    "online_dual" -> "双核"
    else -> "关闭"
}

/** 召回块里被点名的标签名（「关于「X」的记忆」格式）。 */
private val RECALL_TAG_REGEX = Regex("关于「(.+?)」")

/** 从召回块文本提取标签名，再从标签库补层级（L1-L4）。 */
private fun recallLines(recallBlock: String?, tags: List<mychat.framework.entity.TagSummary>): String {
    if (recallBlock == null) return "无召回"
    val names = RECALL_TAG_REGEX.findAll(recallBlock).map { it.groupValues[1] }.distinct()
    if (names.isEmpty()) return "无召回"
    return names.joinToString(" / ") { name ->
        val level = tags.firstOrNull { it.name == name }?.level
        if (level == null) name else "$name (L$level)"
    }
}

/**
 * 调试壳子顶部状态栏（仅 debug 包）：
 * 第一行 Butler 模式 + 本轮技能与置信度，第二行 Memory 召回结果。
 * 右侧「清空标签库」小按钮，点了直接调用 VM。
 */
@Composable
private fun DebugStatusBar(
    debugTurn: DebugTurnState?,
    butlerMode: String,
    tags: List<mychat.framework.entity.TagSummary>,
    onClearTags: () -> Unit,
) {
    val skillLine = debugTurn?.let { turn ->
        val skill = turn.skillId?.let { id -> "Skill: $id" } ?: "Skill: None"
        val conf = turn.confidence?.let { c -> " (置信度: ${"%.2f".format(c)})" }.orEmpty()
        "$skill$conf"
    } ?: "Skill: -"
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Butler: [${butlerModeName(butlerMode)}] | $skillLine",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Memory: [${recallLines(debugTurn?.recallBlock, tags)}]",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onClearTags) {
                Text("清空标签库", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
