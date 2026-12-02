package com.simplechat.app.ui.chat

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.input.TextFieldState
import com.simplechat.app.R

/** 骨架期假动作统一 Toast。 */
private fun toast(context: Context, text: String) {
    Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
}

/** 输入栏上方弹出的假面板种类。 */
private enum class SkeletonPanel { SKILLS, MODELS, SETTINGS, ATTACHMENTS }

/**
 * 骨架输入栏（DeepSeek 式，两层结构）：
 * 外层圆角 Surface（surfaceVariant + 浅阴影）；上层输入区（附件 / 文本 / 发送），
 * 下层工具栏（技能路由下拉 / 技能 / 模型 在左，对话设置 在右）。
 * 技能路由下拉接真实设置（setButlerMode 持久化），其余面板仍是假数据，点了给 Toast。
 */
@Composable
fun MinimalInputBar(
    textFieldState: TextFieldState,
    isStreaming: Boolean,
    skills: List<String>,
    models: List<String>,
    reasoningLevels: List<String>,
    butlerMode: String,
    onButlerModeChange: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var panel by remember { mutableStateOf<SkeletonPanel?>(null) }
    var modeMenu by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        panel?.let { kind ->
            SkeletonPanelCard(
                kind = kind,
                skills = skills,
                models = models,
                onDismiss = { panel = null },
            )
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            shadowElevation = 2.dp,
        ) {
            Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box {
                        IconButton(onClick = { modeMenu = true }) {
                            Icon(
                                Icons.Default.SmartToy,
                                contentDescription = "技能路由",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = butlerModeName(butlerMode),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 2.dp, bottom = 6.dp),
                            )
                        }
                        DropdownMenu(expanded = modeMenu, onDismissRequest = { modeMenu = false }) {
                            ButlerModeOption("智能·本地向量（推荐）", butlerMode == "local_vector") {
                                modeMenu = false; onButlerModeChange("local_vector")
                            }
                            ButlerModeOption("极速·离线正则", butlerMode == "regex") {
                                modeMenu = false; onButlerModeChange("regex")
                            }
                            ButlerModeOption("单核·在线大模型兼职", butlerMode == "online_single") {
                                modeMenu = false; onButlerModeChange("online_single")
                            }
                            ButlerModeOption("双核·小模型专选", butlerMode == "online_dual") {
                                modeMenu = false; onButlerModeChange("online_dual")
                            }
                            ButlerModeOption("关闭", butlerMode == "none") {
                                modeMenu = false; onButlerModeChange("none")
                            }
                        }
                    }
                    IconButton(onClick = { panel = SkeletonPanel.SKILLS }) {
                        Icon(Icons.Default.Build, contentDescription = "技能", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { panel = SkeletonPanel.MODELS }) {
                        Icon(Icons.Default.SmartToy, contentDescription = "模型", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = { panel = SkeletonPanel.SETTINGS }) {
                        Icon(Icons.Default.Tune, contentDescription = "对话设置", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { panel = SkeletonPanel.ATTACHMENTS }) {
                        Icon(Icons.Default.Add, contentDescription = "添加附件")
                    }
                    BasicTextField(
                        state = textFieldState,
                        modifier = Modifier.weight(1f).padding(vertical = 8.dp).heightIn(max = 120.dp),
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
                    val hasText = textFieldState.text.isNotBlank()
                    IconButton(
                        onClick = { if (isStreaming) onStop() else onSend() },
                        enabled = hasText || isStreaming,
                        modifier = Modifier.size(40.dp).then(
                            if (isStreaming) Modifier.background(Color(0xFFE53935), RoundedCornerShape(8.dp))
                            else if (hasText) Modifier.background(Color.Black, CircleShape)
                            else Modifier,
                        ),
                    ) {
                        Icon(
                            imageVector = if (isStreaming) Icons.Default.Stop else Icons.Default.ArrowUpward,
                            contentDescription = stringResource(
                                if (isStreaming) R.string.minimal_input_stop else R.string.input_send,
                            ),
                            tint = Color.White,
                        )
                    }
                }
            }
        }
    }
}

/** 技能路由下拉项：当前模式打勾，选中即持久化切换。 */
@Composable
private fun ButlerModeOption(text: String, selected: Boolean, onPick: () -> Unit) {
    DropdownMenuItem(
        text = {
            Text(
                text = if (selected) "✓ $text" else text,
                style = MaterialTheme.typography.bodyLarge,
            )
        },
        onClick = onPick,
    )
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
        SkeletonPanel.SKILLS -> "选择技能" to skills
        SkeletonPanel.MODELS -> "选择模型" to models
        SkeletonPanel.SETTINGS -> "对话设置" to listOf("思考档位", "联网搜索", "安全提醒")
        SkeletonPanel.ATTACHMENTS -> "添加附件" to listOf("相册", "文件", "拍照")
    }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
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
