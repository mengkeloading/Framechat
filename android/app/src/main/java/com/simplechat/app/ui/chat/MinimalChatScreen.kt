package com.simplechat.app.ui.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * 极简聊天页（调试期）：只读 ChatViewModel 的公开状态，静态渲染。
 * 消息列表 / 输入栏 / Markdown 全部停用 —— 目标是不崩，进设置页读 last-crash.txt。
 * 定位真凶后逐项恢复。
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
            Text(
                text = "调试模式：聊天内容已停用，请到设置页查看崩溃日志",
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}
