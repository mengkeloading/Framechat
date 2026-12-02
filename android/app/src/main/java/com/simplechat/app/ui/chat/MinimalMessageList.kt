package com.simplechat.app.ui.chat

import android.content.Context
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.simplechat.app.R
import com.simplechat.app.net.ReplyBlock
import com.simplechat.app.ui.common.BubbleShapeOut
import com.simplechat.app.ui.markdown.MarkdownWithMath

/** 骨架期所有按钮都是假动作：点了给一句 Toast，不动真实状态。 */
private fun toast(context: Context, text: String) {
    Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
}

/**
 * 骨架消息列表：用户靠右、助手靠左的气泡流。
 * 每条可展开折叠（处理详情 / 思考过程 + 工具卡片），底部带悬浮操作栏。
 */
@Composable
fun MinimalMessageList(
    messages: List<UiMessage>,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.scrollToItem(messages.lastIndex)
    }
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
    ) {
        items(messages, key = { it.id }) { message ->
            /*
             * ErrorBoundary（数据层）：Compose 编译器禁止 try-catch 包裹 composable
             * 调用，所以防线前移到组合之前 —— 单条消息的派生/校验异常在此拦截，
             * 只降级这一条（占位符），整列表与进程不受影响。
             */
            val safe = runCatching { message.renderSafe() }.getOrNull()
            when {
                safe == null -> CorruptedMessageCard()
                message.role == MessageRole.USER -> UserBubble(message)
                else -> AssistantBubble(message)
            }
        }
    }
}

/** 渲染前校验：正文超限时抛异常，由 ErrorBoundary 降级为占位符。纯函数、无 Compose。 */
private fun UiMessage.renderSafe() {
    require(content.length <= MaxRenderChars) { "oversized" }
}

private const val MaxRenderChars = 200_000

@Composable
private fun CorruptedMessageCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Text(
            text = stringResource(R.string.message_corrupted_placeholder),
            modifier = Modifier.padding(12.dp),
            color = MaterialTheme.colorScheme.onErrorContainer,
        )
    }
}

/** 气泡底部悬浮操作栏：一排小图标，点击给 Toast。 */
@Composable
private fun BubbleActionBar(actions: List<Pair<ImageVector, String>>) {
    if (actions.isEmpty()) return
    HorizontalDivider(
        modifier = Modifier.padding(top = 8.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
    )
    val context = LocalContext.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
        horizontalArrangement = Arrangement.Start,
    ) {
        actions.forEach { (icon, message) ->
            IconButton(onClick = { toast(context, message) }) {
                Icon(imageVector = icon, contentDescription = message, modifier = Modifier.size(18.dp))
            }
        }
    }
}

/** 用户气泡：靠右、主色背景；有处理详情可展开，底部复制 / 撤回。 */
@Composable
private fun UserBubble(message: UiMessage) {
    val hasReport = !message.originalContent.isNullOrBlank()
    var expanded by remember(message.id) { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.End,
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(0.78f),
            shape = BubbleShapeOut,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
        ) {
            Column(Modifier.padding(12.dp)) {
                if (hasReport) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { expanded = !expanded },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                contentDescription = if (expanded) "折叠处理详情" else "展开处理详情",
                                tint = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Text(
                            text = "处理详情",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f),
                        )
                    }
                    Text(
                        text = message.content,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    AnimatedVisibility(visible = expanded) {
                        Column {
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 8.dp),
                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.2f),
                            )
                            Text(
                                text = message.originalContent!!,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.75f),
                            )
                        }
                    }
                } else {
                    Text(
                        text = message.content,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                BubbleActionBar(
                    actions = listOf(
                        Icons.Filled.ContentCopy to "已复制",
                        Icons.Filled.Undo to "已撤回",
                    ),
                )
            }
        }
    }
}

/** 助手气泡：靠左、浅灰背景；有思考 / 工具块可展开，底部复制 / 朗读 / 重新生成 / 分享。 */
@Composable
private fun AssistantBubble(message: UiMessage) {
    val hasDetails = !message.reasoning.isNullOrBlank() || message.timeline.isNotEmpty()
    var expanded by remember(message.id) { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth()) {
        Card(
            modifier = Modifier.fillMaxWidth(0.88f),
            shape = BubbleShapeOut,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        ) {
            Column(Modifier.padding(12.dp)) {
                if (hasDetails) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { expanded = !expanded },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                contentDescription = if (expanded) "折叠思考过程" else "展开思考过程",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Text(
                            text = "思考与工具",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        )
                    }
                    AnimatedVisibility(visible = expanded) {
                        Column {
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 8.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.2f),
                            )
                            message.reasoning?.takeIf { it.isNotBlank() }?.let { thinking ->
                                Text(
                                    text = thinking,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            message.timeline.forEach { block -> ToolCard(block) }
                        }
                    }
                }
                if (message.content.isNotBlank()) {
                    MarkdownWithMath(
                        content = message.content,
                        streaming = message.streaming,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                BubbleActionBar(
                    actions = listOf(
                        Icons.Filled.ContentCopy to "已复制",
                        Icons.Filled.VolumeUp to "开始朗读",
                        Icons.Filled.Refresh to "已重新生成",
                        Icons.Filled.Share to "分享链接已复制",
                    ),
                )
            }
        }
    }
}

/** 展开区里的工具卡片：搜索 / 浏览网页 / 读取链接等调用记录。 */
@Composable
private fun ToolCard(block: ReplyBlock) {
    val (title, body) = when (block) {
        is ReplyBlock.Thinking -> "思考过程" to block.thinking
        is ReplyBlock.ToolUse -> "调用工具：${block.name}" to buildString {
            if (block.queries.isNotEmpty()) append("查询：\n${block.queries.joinToString("\n")}")
            if (block.url.isNotBlank()) append(if (block.queries.isNotEmpty()) "\n" else "").append("打开：${block.url}")
            if (block.pattern.isNotBlank()) append(if (block.queries.isNotEmpty() || block.url.isNotBlank()) "\n" else "").append("查找：${block.pattern}")
        }
        is ReplyBlock.SearchResult -> "搜索结果" to (if (block.failed) "搜索失败" else "${block.results.size} 个来源")
        is ReplyBlock.FetchResult -> "已阅读网页" to (block.title ?: block.url)
        is ReplyBlock.Text -> null to null
    }
    if (title == null) return
    Card(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(8.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            if (!body.isNullOrBlank()) {
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
    Spacer(Modifier.size(6.dp))
}
