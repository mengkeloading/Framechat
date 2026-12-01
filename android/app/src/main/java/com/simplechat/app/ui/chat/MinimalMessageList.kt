package com.simplechat.app.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.simplechat.app.R
import com.simplechat.app.ui.markdown.MarkdownWithMath

/**
 * 极简消息列表：用户靠右、助手靠左的卡片流。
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
                message.role == MessageRole.USER -> UserCard(message)
                else -> AssistantCard(message)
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

@Composable
private fun UserCard(message: UiMessage) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Text(
            text = message.content,
            modifier = Modifier.padding(12.dp),
            color = MaterialTheme.colorScheme.onPrimaryContainer,
        )
    }
}

@Composable
private fun AssistantCard(message: UiMessage) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(12.dp)) {
            if (!message.reasoning.isNullOrBlank()) {
                Text(
                    text = message.reasoning,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 4.dp),
                )
            }
            if (message.content.isNotBlank()) {
                MarkdownWithMath(
                    content = message.content,
                    streaming = message.streaming,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
