package com.simplechat.app.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Checkroom
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.input.TextFieldState
import com.simplechat.app.R

/** 骨架期假动作统一 Toast（同包复用 MinimalMessageList 的会跨文件，私有不可见）。 */
private fun toast(context: Context, text: String) {
    Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
}

/** 输入栏上方弹出的假面板种类。 */
private enum class SkeletonPanel { SKILLS, MODELS, SETTINGS, ATTACHMENTS }

/**
 * 骨架输入栏（DeepSeek 式）：圆角大输入框 + 左（模式 / 模型 / 设置）右（附件 / 发送）。
 * 所有弹窗都是假数据，点了给 Toast。
 */
@Composable
fun MinimalInputBar(
    textFieldState: TextFieldState,
    isStreaming: Boolean,
    skills: List<String>,
    models: List<String>,
    reasoningLevels: List<String>,
    onSend: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var panel by remember { mutableStateOf<SkeletonPanel?>(null) }
    var thinkingIndex by remember { mutableStateOf(reasoningLevels.lastIndex) }
    Column(modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        panel?.let { kind ->
            SkeletonPanelCard(
                kind = kind,
                skills = skills,
                models = models,
                onDismiss = { panel = null },
            )
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { panel = SkeletonPanel.SKILLS }) {
                    Icon(Icons.Filled.Checkroom, contentDescription = "模式切换")
                }
                IconButton(onClick = { panel = SkeletonPanel.MODELS }) {
                    Icon(Icons.Filled.SmartToy, contentDescription = "模型选择")
                }
                IconButton(onClick = { panel = SkeletonPanel.SETTINGS }) {
                    Icon(Icons.Filled.Settings, contentDescription = "设置")
                }
                BasicTextField(
                    state = textFieldState,
                    modifier = Modifier.weight(1f).padding(vertical = 8.dp),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    decorator = { innerTextField ->
                        if (textFieldState.text.isEmpty()) {
                            Text(
                                text = stringResource(R.string.input_hint),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        innerTextField()
                    },
                )
                IconButton(onClick = { panel = SkeletonPanel.ATTACHMENTS }) {
                    Icon(Icons.Filled.Add, contentDescription = "添加附件")
                }
                IconButton(onClick = if (isStreaming) onStop else onSend) {
                    Icon(
                        imageVector = if (isStreaming) Icons.Filled.Stop else Icons.AutoMirrored.Filled.Send,
                        contentDescription = stringResource(
                            if (isStreaming) R.string.minimal_input_stop else R.string.input_send,
                        ),
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "思考档位",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier)
            reasoningLevels.forEachIndexed { index, level ->
                val selected = index == thinkingIndex
                Box(
                    modifier = Modifier
                        .heightIn(min = 28.dp)
                        .clickable {
                            thinkingIndex = index
                            toast(context, "已切换思考档位：$level")
                        }
                        .then(
                            if (selected) Modifier.background(
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                                RoundedCornerShape(14.dp),
                            ) else Modifier,
                        )
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = level,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** 输入栏上方的假面板：圆角卡片，选项点了 Toast 后收起。 */
@Composable
private fun SkeletonPanelCard(
    kind: SkeletonPanel,
    skills: List<String>,
    models: List<String>,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val (title, items) = when (kind) {
        SkeletonPanel.SKILLS -> "选择模式" to skills
        SkeletonPanel.MODELS -> "选择模型" to models
        SkeletonPanel.SETTINGS -> "设置" to listOf("对话设置", "第三方接入", "关于")
        SkeletonPanel.ATTACHMENTS -> "添加附件" to listOf("相册", "文件", "拍照")
    }
    Card(
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "关闭",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            items.forEach { item ->
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .clickable {
                            onDismiss()
                            toast(context, "已选择：$item")
                        }
                        .padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = item,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}
