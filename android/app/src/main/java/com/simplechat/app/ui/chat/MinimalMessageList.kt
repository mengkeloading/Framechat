package com.simplechat.app.ui.chat

import android.content.Context
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.KeyboardArrowDown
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
import androidx.compose.material3.Surface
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
import mychat.framework.entity.Notice

/** 骨架期所有按钮都是假动作：点了给一句 Toast，不动真实状态。 */
private fun toast(context: Context, text: String) {
    Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
}

/**
 * 骨架消息列表：用户靠右、助手靠左的气泡流。
 * 助手消息顶部有「已深度思考」折叠区（展开是浅色 Surface + 左侧 2dp 竖线），
 * 气泡底部带悬浮操作栏（复制 / 撤回 / 重新生成 / 分享 / 朗读）。
 */
@Composable
fun MinimalMessageList(
    messages: List<UiMessage>,
    previewMode: String = "",
    inputFolds: Map<String, String> = emptyMap(),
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
                message.role == MessageRole.USER -> UserBubble(message, inputFolds)
                else -> AssistantBubble(message, previewMode)
            }
        }
    }
}

/**
 * 渲染前校验：正文超限时抛异常，由 ErrorBoundary 降级为占位符。纯函数、无 Compose。
 */
private fun UiMessage.renderSafe() {
    require(content.length <= MaxRenderChars) { "oversized" }
}

/**
 * 契约3兑底：主显示区绝不出现 think 标签或思考字段。
 * 上游偶发把思考直接吐进正文（未走 reasoning 独立字段），渲染前成对剥离，
 * 再清掉漏网的单个开/闭标记。
 */
private val THINK_BLOCK = Regex("<think[^>]*>.*?</think\\s*>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
private val THINK_LEFTOVER = Regex("</?think[^>]*>", RegexOption.IGNORE_CASE)
private fun stripThinkTags(text: String): String =
    THINK_LEFTOVER.replace(THINK_BLOCK.replace(text, ""), "")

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
    val context = LocalContext.current
    if (actions.isEmpty()) return
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        actions.forEach { (icon, message) ->
            IconButton(onClick = { toast(context, message) }) {
                Icon(imageVector = icon, contentDescription = message, modifier = Modifier.size(18.dp))
            }
        }
    }
}

/**
 * 用户气泡：靠右、主色背景；底部复制 / 撤回。
 * A 侧契约：主显示区永远显示用户打出的原话；仅当模块改写发生时
 * （[inputFolds] 有该条记录且与原话不同）才显示「查看提纯后文本」折叠入口。
 */
@Composable
private fun UserBubble(message: UiMessage, inputFolds: Map<String, String> = emptyMap()) {
    val processed = inputFolds[message.id]?.takeIf { it != message.content }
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
                Text(
                    text = message.content,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                HorizontalDivider(
                    modifier = Modifier.padding(top = 8.dp),
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.2f),
                )
                if (processed != null) {
                    var processedExpanded by remember(message.id) { mutableStateOf(false) }
                    Text(
                        text = if (processedExpanded) processed else "查看提纯后文本",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { processedExpanded = !processedExpanded }
                            .padding(top = 4.dp),
                    )
                }
                BubbleActionBar(
                    actions = listOf(
                        Icons.Default.ContentCopy to "已复制",
                        Icons.Default.Undo to "已撤回",
                    ),
                )
            }
        }
    }
}

/**
 * 助手气泡：靠左、无背景；顶部「已深度思考」折叠区（做+想），主显示区正文，
 * 副折叠区按四层展现契约易位：
 * - 情形 A（模块改写 / 预览强制）：主 = 处理后文本，副 = 「查看原话」→ 模型原始长文本；

 * - 正文绝不出现 think 标签或思考字段（[stripThinkTags] 兑底剥离）。
 */
@Composable
private fun AssistantBubble(message: UiMessage, previewMode: String = "") {
    val hasDetails = !message.reasoning.isNullOrBlank() || message.timeline.isNotEmpty()
    Column(modifier = Modifier.fillMaxWidth()) {
        if (hasDetails) {
            var expanded by remember(message.id) { mutableStateOf(false) }
            Column(Modifier.padding(start = 4.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { expanded = !expanded }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowDown,
                        contentDescription = if (expanded) "折叠思考过程" else "展开思考过程",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "已深度思考",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }
                AnimatedVisibility(visible = expanded) {
                    Row(verticalAlignment = Alignment.Top) {
                        Box(
                            modifier = Modifier
                                .width(2.dp)
                                .fillMaxHeight()
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
                        )
                        Surface(
                            modifier = Modifier.weight(1f),
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                        ) {
                            Column(Modifier.padding(12.dp)) {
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
                }
            }
        }
        if (stripThinkTags(message.content).isNotBlank()) {
            MarkdownWithMath(
                content = stripThinkTags(message.content),
                streaming = message.streaming,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        (message.notice as? Notice.OutputFallback)?.let {
            Text(
                text = stringResource(R.string.notice_output_fallback),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        val trashBlocks = message.timeline.filter { block ->
            (block as? ReplyBlock.SearchResult)?.isTrash == true ||
                (block as? ReplyBlock.FetchResult)?.isTrash == true
        }
        val rewritten = previewMode == "module" ||
            (message.originalContent != null && message.originalContent != message.content)
        when {
            // 情形 A：主显示区 = 模块处理后文本；副折叠区入口「查看原话」展开原始长文本
            rewritten -> {
                var originalExpanded by remember(message.id) { mutableStateOf(false) }
                Text(
                    text = if (originalExpanded) (message.originalContent ?: message.content) else "查看原话",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { originalExpanded = !originalExpanded }
                        .padding(top = 4.dp),
                )
            }
            // 情形 B：主显示区 = 模型原文；副折叠区 = 框架剔除死内容后的活内容
            trashBlocks.isNotEmpty() -> {
                var liveExpanded by remember(message.id) { mutableStateOf(false) }
                val liveBlocks = message.timeline.filter { block ->
                    when (block) {
                        is ReplyBlock.SearchResult -> !block.isTrash
                        is ReplyBlock.FetchResult -> !block.isTrash
                        else -> true
                    }
                }
                Text(
                    text = if (liveExpanded) "活内容（死内容已剔除）" else "已剔除 ${trashBlocks.size} 块死内容 · 查看活内容",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { liveExpanded = !liveExpanded }
                        .padding(top = 4.dp),
                )
                AnimatedVisibility(visible = liveExpanded) {
                    Column(Modifier.padding(top = 4.dp)) {
                        Text(
                            text = message.content,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        liveBlocks.forEach { block -> ToolCard(block) }
                    }
                }
            }
        }
        BubbleActionBar(
            actions = listOf(
                Icons.Default.ContentCopy to "已复制",
                Icons.Default.Refresh to "已重新生成",
                Icons.Default.Share to "分享链接已复制",
                Icons.Default.VolumeUp to "开始朗读",
            ),
        )
    }
}

/** 展开区里的工具卡片：搜索 / 浏览网页 / 调用工具等调用记录。死内容先折叠成占位行，点击展开。 */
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
    val isTrash = when (block) {
        is ReplyBlock.SearchResult -> block.isTrash
        is ReplyBlock.FetchResult -> block.isTrash
        else -> false
    }
    if (isTrash) {
        var expanded by remember(block) { mutableStateOf(false) }
        Text(
            text = if (expanded) "$title${if (!body.isNullOrBlank()) "：$body" else ""}" else stringResource(R.string.dead_content_collapsed),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(top = 6.dp),
        )
        Spacer(Modifier.size(6.dp))
        return
    }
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
