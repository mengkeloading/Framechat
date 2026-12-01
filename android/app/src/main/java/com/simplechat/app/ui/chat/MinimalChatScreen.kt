package com.simplechat.app.ui.chat

import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd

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
            if (vm.messages.isEmpty()) {
                EmptyState(modifier = Modifier.fillMaxSize())
            } else {
                MinimalMessageList(
                    messages = vm.messages,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            MinimalInputBar(
                textFieldState = inputState,
                isStreaming = vm.isStreaming,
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
