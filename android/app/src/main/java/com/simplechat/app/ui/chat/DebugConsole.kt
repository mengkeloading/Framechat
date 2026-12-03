package com.simplechat.app.ui.chat

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import mychat.framework.butler.DualModelRouter
import mychat.framework.butler.LocalVectorRouter
import mychat.framework.butler.RegexRouter
import mychat.framework.butler.SingleModelRouter

/**
 * 调试控制台（Dev Console）面板：极简抽屉内容，纯文字按钮。
 *
 * 四个区：路由引擎切换 / 记忆系统操作 / 会话与上下文 / 数据回显。
 * 所有操作只调 ChatViewModel 的公开命令，出错弹 Toast，不崩溃。
 */
@Composable
fun DebugConsolePanel(vm: ChatViewModel, onDismissRequest: () -> Unit) {
    val context = LocalContext.current
    var showMemory by remember { mutableStateOf(false) }
    var showPrompt by remember { mutableStateOf(false) }
    var showRaw by remember { mutableStateOf(false) }

    fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    fun previewLabel(mode: String): String = when (mode) {
        "module" -> "情形 A · 有模块"
        "no_module" -> "情形 B · 无模块"
        else -> "关闭"
    }

    fun cyclePreviewMode() {
        val next = when (vm.uiPreviewMode) {
            "" -> "module"
            "module" -> "no_module"
            else -> ""
        }
        vm.uiPreviewMode = next
        toast("UI 预览模式：${previewLabel(next)}")
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(16.dp)
            .verticalScroll(rememberScrollState())
            .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(28.dp)),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "调试控制台",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = onDismissRequest) {
                        Icon(Icons.Filled.Menu, contentDescription = "关闭")
                    }
                }
                HorizontalDivider()

                SectionLabel("路由引擎")
                ButlerModeRow(vm, "极速·离线正则", RegexRouter.ID, onChanged = { toast("已切换：$it") })
                ButlerModeRow(vm, "智能·本地向量", LocalVectorRouter.ID, onChanged = { toast("已切换：$it") })
                ButlerModeRow(vm, "单核·在线兼职", SingleModelRouter.ID, onChanged = { toast("已切换：$it") })
                ButlerModeRow(vm, "双核·在线专职", DualModelRouter.ID, onChanged = { toast("已切换：$it") })

                HorizontalDivider()
                SectionLabel("记忆系统")
                DebugAction("查看当前记忆库") {
                    runCatching { vm.debugShowMemory() }
                        .onFailure { toast("读取记忆失败：" + it.message) }
                    showMemory = true
                }
                DebugAction("强制触发压缩整理") {
                    runCatching { vm.debugForceConsolidate() }
                        .onFailure { toast("整理失败：" + it.message) }
                }
                DebugAction("清空全部记忆") {
                    runCatching { vm.debugClearMemory() }
                        .onFailure { toast("清空失败：" + it.message) }
                }

                HorizontalDivider()
                SectionLabel("会话与上下文")
                DebugAction("查看当前会话 Prompt") {
                    showPrompt = true
                }

                HorizontalDivider()
                SectionLabel("模块引擎")
                vm.debugModuleEngines().forEach {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }

                HorizontalDivider()
                SectionLabel("UI 展现预览")
                DebugAction("UI 预览模式：${previewLabel(vm.uiPreviewMode)}") {
                    cyclePreviewMode()
                }
                DebugAction("查看原始流") {
                    showRaw = true
                }

                HorizontalDivider()
                SectionLabel("机制日志（[Reflex] / [Loop] / [Profile]）")
                com.simplechat.app.log.UsageLog.recent(40).forEach { line ->
                    Text(line, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }

                HorizontalDivider()
                SectionLabel("数据回显（最近一轮）")
                vm.debugInputReports().take(3).forEach { line ->
                    Text(line, style = MaterialTheme.typography.bodySmall)
                }
                vm.debugOutputReports().take(3).forEach { line ->
                    Text(line, style = MaterialTheme.typography.bodySmall)
                }
            }

    if (showMemory) {
        DebugTextDialog(
            title = "当前记忆库",
            text = vm.memoryDumpText ?: "（空）",
            onDismissRequest = { showMemory = false },
        )
    }
    if (showPrompt) {
        DebugTextDialog(
            title = "当前会话 Prompt",
            text = vm.lastRequestPrompt.ifBlank { "（尚未发送请求）" },
            onDismissRequest = { showPrompt = false },
        )
    }
    if (showRaw) {
        DebugTextDialog(
            title = "原始流 JSON（模型原文 + 思考 + 过程块）",
            text = vm.debugRawJson() ?: "（本轮尚未产生原始流）",
            onDismissRequest = { showRaw = false },
        )
    }
}

@Composable
private fun ButlerModeRow(
    vm: ChatViewModel,
    label: String,
    modeId: String,
    onChanged: (String) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = vm.butlerMode == modeId,
            onClick = {
                runCatching { vm.setButlerMode(modeId) }
                    .onFailure { onChanged("切换失败：" + it.message) }
                    .onSuccess { onChanged(label) }
            },
        )
        Text(label)
    }
}

@Composable
private fun DebugAction(label: String, onClick: () -> Unit) {
    TextButton(onClick = onClick) { Text(label) }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold,
    )
}

@Composable
private fun DebugTextDialog(title: String, text: String, onDismissRequest: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(28.dp)) {
        Column(
            modifier = Modifier.padding(24.dp).heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(text, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = onDismissRequest) { Text("关闭") }
        }
    }
}
