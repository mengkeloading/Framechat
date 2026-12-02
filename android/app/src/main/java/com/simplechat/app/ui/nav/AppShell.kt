package com.simplechat.app.ui.nav

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.simplechat.app.App
import com.simplechat.app.ui.RootScreen
import com.simplechat.app.ui.common.AppIcons
import kotlinx.coroutines.launch

/**
 * 三个页面的外壳：抽屉切换，不用底部导航。
 *
 * 为什么从底栏改成抽屉：聊天页的输入框占着底部整条，底栏在键盘弹起时
 * 会和它抢空间；抽屉从侧边滑出，任何时候都不占版面。
 */
enum class HomeTab { CHAT, MEMORY, SETTINGS }

@Composable
fun AppShell() {
    val context = LocalContext.current
    val container = (context.applicationContext as App).container
    val settings by container.settingsStore.flow.collectAsStateWithLifecycle(initialValue = null)
    var tab by rememberSaveable { mutableStateOf(HomeTab.CHAT) }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    ModalNavigationDrawer(
        drawerState = drawer,
        drawerContent = {
            ModalDrawerSheet {
                Spacer(Modifier.height(48.dp))
                DrawerItem("对话", tab == HomeTab.CHAT) {
                    tab = HomeTab.CHAT
                    scope.launch { drawer.close() }
                }
                DrawerItem("记忆", tab == HomeTab.MEMORY) {
                    tab = HomeTab.MEMORY
                    scope.launch { drawer.close() }
                }
                DrawerItem("设置", tab == HomeTab.SETTINGS) {
                    tab = HomeTab.SETTINGS
                    scope.launch { drawer.close() }
                }
            }
        },
    ) {
        Column(Modifier.fillMaxSize().background(NavPalette.background())) {
            when (tab) {
                HomeTab.CHAT -> Box(Modifier.fillMaxSize()) {
                    RootScreen()
                    // 聊天页占满屏，靠左上角 ☰ 拉抽屉
                    DrawerHandle { scope.launch { drawer.open() } }
                }
                HomeTab.MEMORY -> MemoryHomeScreen(
                    variant = IconVariant.of(settings?.iconVariant),
                    onMenu = { scope.launch { drawer.open() } },
                )
                HomeTab.SETTINGS -> SettingsHomeScreen(
                    onMenu = { scope.launch { drawer.open() } },
                )
            }
        }
    }
}

@Composable
private fun DrawerItem(label: String, selected: Boolean, onClick: () -> Unit) {
    NavigationDrawerItem(
        label = { Text(label, fontSize = NavType.body) },
        selected = selected,
        onClick = onClick,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
    )
}

/** 左上角的 ☰：三屏共用，位置固定，避免每屏各画一套。 */
@Composable
private fun DrawerHandle(onOpen: () -> Unit) {
    Box(Modifier.fillMaxSize().statusBarsPadding().padding(start = 8.dp, top = 4.dp)) {
        Icon(
            imageVector = AppIcons.Menu,
            contentDescription = "菜单",
            tint = NavPalette.secondaryText(),
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .clickable(onClick = onOpen)
                .padding(8.dp),
        )
    }
}

/** 记忆页的空状态：图标 + 一句话。 */
@Composable
private fun MemoryHomeScreen(variant: IconVariant, onMenu: () -> Unit) {
    Box(Modifier.fillMaxSize().background(NavPalette.background())) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                VariantIcon(
                    variant = variant,
                    modifier = Modifier.size(48.dp),
                    tint = NavPalette.tertiaryText(),
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "还没有记忆，聊几句就有",
                    fontSize = NavType.body,
                    color = NavPalette.secondaryText(),
                )
            }
        }
        DrawerHandle(onOpen = onMenu)
    }
}

/** 设置页骨架：四个卡片入口，点了进占位页。 */
@Composable
private fun SettingsHomeScreen(onMenu: () -> Unit) {
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    val items = listOf(
        "数据管理" to AppIcons.Database,
        "AI 供应商管理" to AppIcons.Server,
        "通用设置" to AppIcons.Settings,
        "拓展管理" to AppIcons.Sparkles,
    )
    Box(Modifier.fillMaxSize().background(NavPalette.background())) {
        Column(
            Modifier.fillMaxSize().statusBarsPadding().padding(top = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "设置",
                fontSize = NavType.title,
                fontWeight = FontWeight.SemiBold,
                color = NavPalette.primaryText(),
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            )
            items.forEach { (item, icon) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(CircleShape)
                        .background(NavPalette.secondary())
                        .clickable { opened = item }
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = NavPalette.accent(),
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(Modifier.width(16.dp))
                    Text(
                        text = item,
                        fontSize = NavType.body,
                        color = NavPalette.primaryText(),
                        modifier = Modifier.weight(1f),
                    )
                    Text(text = "›", fontSize = NavType.body, color = NavPalette.tertiaryText())
                }
            }
        }
        if (opened != null) {
            // 空白页：先占位，内容后面做
            Box(
                Modifier
                    .fillMaxSize()
                    .background(NavPalette.background())
                    .clickable { opened = null },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = opened + "（待做）",
                    fontSize = NavType.body,
                    color = NavPalette.secondaryText(),
                )
            }
        }
        DrawerHandle(onOpen = onMenu)
    }
}

/**
 * 新骨架的配色：按设计稿的十六进制值。
 *
 * 不复用主题里的 `TextPrimary*`（那是「正文色 × alpha」体系）——
 * 这三屏是全新的、还没接壁纸与主题色，先按绝对值来，等接上主题再统一。
 */
internal object NavPalette {
    private data class NavColors(
        val background: Color,
        val secondary: Color,
        val primaryText: Color,
        val secondaryText: Color,
        val accent: Color,
    )

    private val light = NavColors(
        background = Color(0xFFFFFFFF),
        secondary = Color(0xFFF5F5F7),
        primaryText = Color(0xFF1D1D1F),
        secondaryText = Color(0xFF86868B),
        accent = Color(0xFF0A84FF),
    )
    private val dark = NavColors(
        background = Color(0xFF000000),
        secondary = Color(0xFF1C1C1E),
        primaryText = Color(0xFFF5F5F7),
        secondaryText = Color(0xFF98989D),
        accent = Color(0xFF0A84FF),
    )

    @Composable private fun colors(): NavColors =
        if (MaterialTheme.colorScheme.background.luminance() < 0.5f) dark else light

    @Composable fun background(): Color = colors().background
    @Composable fun secondary(): Color = colors().secondary
    @Composable fun primaryText(): Color = colors().primaryText
    @Composable fun secondaryText(): Color = colors().secondaryText
    @Composable fun tertiaryText(): Color = colors().secondaryText.copy(alpha = 0.6f)
    @Composable fun accent(): Color = colors().accent

    private fun Color.luminance(): Float = 0.2126f * red + 0.7152f * green + 0.0722f * blue
}

/** 字号：22 / 16 / 14 / 12。 */
internal object NavType {
    val title = 22.sp
    val body = 16.sp
    val caption = 12.sp
    val detail = 14.sp
}
