package com.ai.assistance.operit.ui.main.layout

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.ui.common.NavItem
import com.ai.assistance.operit.ui.features.settings.screens.CompanionSettingsDialog
import com.ai.assistance.operit.ui.features.settings.screens.AssistantTargetPicker
import com.ai.assistance.operit.ui.features.settings.screens.InternalStatePanel
import com.ai.assistance.operit.data.model.ActivePrompt
import com.ai.assistance.operit.data.preferences.ActivePromptManager
import com.ai.assistance.operit.ui.features.settings.screens.SpaceLinkCard
import com.ai.assistance.operit.ui.main.navigation.NavigationEntrySpec
import com.ai.assistance.operit.ui.main.screens.Screen
import com.ai.assistance.operit.ui.main.screens.ScreenRouteRegistry
import com.ai.assistance.operit.ui.theme.LocalAppThemeScope

internal enum class VioTab { HOME, CHAT, SPACE, TOOLS, LIFE, PRIVATE, MINE, DETAIL }
// Only the tabbed host supplies Space, Life, Tools and Mine. The wide sidebar
// still needs the corresponding destinations inside Settings and Toolbox.
internal val LocalVioTabs = staticCompositionLocalOf { false }
private val toolItems = setOf(NavItem.Packages, NavItem.Toolbox, NavItem.ShizukuCommands, NavItem.Workflow, NavItem.ToolPermissions)

internal fun vioTools(items: List<NavItem>) =
    (items.filter { it in toolItems } + NavItem.ToolPermissions).distinct()

internal fun vioMine(items: List<NavItem>) =
    (items.filter { it !in toolItems && it != NavItem.Terminal && it != NavItem.AiChat && it != NavItem.MemoryBase } +
        listOf(NavItem.ChatHistorySettings, NavItem.TokenConfig)).distinct()

/** All host destinations and plugin routes remain real routes; root pages share one appearance. */
@Composable
internal fun VioShell(
    currentScreen: Screen,
    navItems: List<NavItem>,
    pluginEntries: List<NavigationEntrySpec>,
    onOpenScreen: (Screen) -> Unit,
    onOpenPlugin: (NavigationEntrySpec) -> Unit,
    isNetworkAvailable: Boolean,
    networkType: String,
    canGoBack: Boolean,
    content: @Composable (shellBack: (() -> Unit)?) -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(if (currentScreen is Screen.AiChat) VioTab.HOME else VioTab.DETAIL) }
    var origin by rememberSaveable { mutableStateOf(VioTab.MINE) }
    val chatNavigation = requireNotNull(LocalChatNavigation.current)
    LaunchedEffect(chatNavigation.externalRequest) {
        if (chatNavigation.externalRequest > 0) tab = VioTab.CHAT
    }
    val themeScope = LocalAppThemeScope.current
    val focus = LocalFocusManager.current
    fun root(destination: VioTab) {
        focus.clearFocus()
        if (destination == VioTab.CHAT) {
            chatNavigation.showDirectory()
            onOpenScreen(ScreenRouteRegistry.defaultScreenForNavItem(NavItem.AiChat))
        }
        tab = destination
    }
    fun openDestination(item: NavItem) {
        origin = tab
        tab = VioTab.DETAIL
        onOpenScreen(ScreenRouteRegistry.defaultScreenForNavItem(item))
    }
    var previousScreen by remember { mutableStateOf(currentScreen) }
    LaunchedEffect(currentScreen) {
        // Routes opened by tools, history or settings must not remain hidden under a root page.
        if (currentScreen != previousScreen) {
            if (currentScreen is Screen.AiChat) {
                if (tab == VioTab.DETAIL) tab = VioTab.CHAT
            } else if (tab != VioTab.DETAIL) {
                origin = tab; tab = VioTab.DETAIL
            }
            previousScreen = currentScreen
        }
    }
    val conversation = tab == VioTab.CHAT && currentScreen is Screen.AiChat && !chatNavigation.directoryVisible
    SideEffect { themeScope?.conversationVisible = conversation }
    val appContext = LocalContext.current.applicationContext
    LaunchedEffect(tab, conversation) {
        if (tab != VioTab.DETAIL) com.ai.assistance.operit.core.awareness.SoftwareAwareness.record(
            appContext, "page", "打开软件页面", "navigation",
            org.json.JSONObject().put("route", if (conversation) "conversation" else tab.name.lowercase()))
    }
    val back: () -> Unit = {
        focus.clearFocus()
        if (conversation) chatNavigation.showDirectory() else tab = origin
    }
    BackHandler(enabled = conversation) { back() }
    BackHandler(enabled = tab != VioTab.HOME && tab != VioTab.DETAIL && !conversation) { root(VioTab.HOME) }
    BackHandler(enabled = tab == VioTab.DETAIL && !canGoBack) { back() }

    val routeVisible = tab == VioTab.CHAT || tab == VioTab.DETAIL
    CompositionLocalProvider(LocalRouteSurfaceVisible provides routeVisible, LocalVioTabs provides true) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                // Keep the route/service mounted while browsing root pages.
                Box(if (routeVisible) Modifier.fillMaxSize() else Modifier.fillMaxSize().clearAndSetSemantics {}.layout { measurable, constraints ->
                    val measured = measurable.measure(constraints)
                    layout(measured.width, measured.height) { /* Kept in composition, never placed or hit-tested. */ }
                }) {
                    content(back)
                }
                when (tab) {
                    VioTab.HOME -> HomePage()
                    VioTab.SPACE -> CompanionSettingsDialog(embedded = true) { root(VioTab.HOME) }
                    VioTab.TOOLS -> DestinationPage("工具", "把需要的能力放在手边",
                        vioTools(navItems), pluginEntries, ::openDestination,
                        { entry ->
                            if (entry.action == null) { origin = VioTab.TOOLS; tab = VioTab.DETAIL }
                            onOpenPlugin(entry)
                        })
                    VioTab.MINE -> DestinationPage("我的", "偏好、模型与软件管理",
                        vioMine(navItems),
                        emptyList(), ::openDestination, onOpenPlugin,
                        network = if (isNetworkAvailable) networkType else "网络未连接")
                    VioTab.LIFE -> LifePage(
                        onMemory = { openDestination(NavItem.MemoryBase) },
                        onLedger = {
                            origin = VioTab.LIFE
                            tab = VioTab.DETAIL
                            onOpenScreen(Screen.PersonalLedger)
                        }
                    )
                    VioTab.PRIVATE -> PrivatePage { onOpenScreen(Screen.FunctionalConfig) }
                    VioTab.CHAT, VioTab.DETAIL -> Unit
                }
            }
            if (!conversation) WarmIslandNavigation(if (tab == VioTab.DETAIL) origin else tab, ::root)
        }
    }
}

@Composable
private fun PageFrame(title: String, subtitle: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxSize(), color = com.ai.assistance.operit.ui.theme.rootPageColor()) {
        Column(Modifier.statusBarsPadding().verticalScroll(rememberScrollState()).padding(horizontal = 22.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(title, style = MaterialTheme.typography.headlineLarge)
            Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(4.dp))
            content()
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun HomePage() {
    val context = LocalContext.current
    var role by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(context) {
        ActivePromptManager.getInstance(context).activePromptFlow.collect { active ->
            role = (active as? ActivePrompt.CharacterCard)?.id
        }
    }
    var clockOpen by rememberSaveable { mutableStateOf(false) }
    Surface(Modifier.fillMaxSize(), color = com.ai.assistance.operit.ui.theme.rootPageColor()) {
        Column(Modifier.statusBarsPadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 28.dp)) {
            com.ai.assistance.operit.ui.features.settings.screens.AutonomyHomePanel(role, onOpen = { clockOpen = true }) {
                AssistantTargetPicker(role, true, showExplanation = false, compact = true) { role = it }
                role?.let { com.ai.assistance.operit.ui.features.settings.screens.SubjectLifePanel(it, compact = true) }
            }
        }
    }
    role?.let { selected ->
        if (clockOpen) com.ai.assistance.operit.ui.features.settings.screens.AutonomySheet("自主运行", onClose = { clockOpen = false }) {
            AssistantTargetPicker(selected, true, showExplanation = false) { role = it }
            com.ai.assistance.operit.ui.features.settings.screens.AutonomyDayPanel(selected)
        }
    }
}

@Composable
private fun DestinationPage(
    title: String, subtitle: String, items: List<NavItem>, plugins: List<NavigationEntrySpec>,
    onOpen: (NavItem) -> Unit, onPlugin: (NavigationEntrySpec) -> Unit, network: String? = null,
) {
    PageFrame(title, subtitle) {
        if (network != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Default.Wifi, null, tint = MaterialTheme.colorScheme.secondary)
            Text(network, style = MaterialTheme.typography.labelLarge)
        }
        items.forEach { item ->
            SpaceLinkCard(stringResource(item.titleResId), destinationHint(item), item.icon, onClick = { onOpen(item) })
        }
        if (plugins.isNotEmpty()) {
            Text("已安装扩展", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
            plugins.forEach { entry -> SpaceLinkCard(entry.title, entry.description.orEmpty(), entry.icon, onClick = { onPlugin(entry) }) }
        }
    }
}

private fun destinationHint(item: NavItem): String = when (item) {
    NavItem.AssistantConfig -> "助手形象与语音唤醒"
    NavItem.Packages -> "插件、沙盒包、Skill 与 MCP"
    NavItem.Toolbox -> "命令终端、文件管理、日志与其他工具"
    NavItem.ShizukuCommands -> "手机控制与执行权限"
    NavItem.Workflow -> "编排与运行自动化流程"
    NavItem.ToolPermissions -> "工具的授权与使用范围"
    NavItem.ChatHistorySettings -> "聊天记录的保存、整理与导出"
    NavItem.TokenConfig -> "打开服务商页面，获取 API 密钥"
    NavItem.MemoryBase -> "查看和整理已有记忆"
    NavItem.Settings -> "主题与外观、语音、数据和软件偏好"
    NavItem.Help -> "使用指南与常见问题"
    NavItem.About -> "版本信息与更新"
    else -> "打开管理页面"
}

@Composable
private fun PrivatePage(onOpenModelSettings: () -> Unit) {
    val context = LocalContext.current
    var role by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { role = (ActivePromptManager.getInstance(context).getActivePrompt() as? ActivePrompt.CharacterCard)?.id }
    PageFrame("私域", "只展开他愿意向你开放的部分") {
        AssistantTargetPicker(role, true) { role = it }
        val selected = role
        if (selected == null) Text("先选择一位助手。")
        else key(selected) {
            var privateSection by remember { mutableStateOf("内部状态") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("内部状态", "梦醒随记").forEach { label ->
                    FilterChip(selected = privateSection == label, onClick = { privateSection = label }, label = { Text(label) })
                }
            }
            if (privateSection == "内部状态") InternalStatePanel(selected, onOpenModelSettings)
            else {
                com.ai.assistance.operit.ui.features.settings.screens.ActivityNotesPanel(selected, wakingOnly = true)
                TextButton(onClick = { privateSection = "内部状态" }) { Text("返回内部状态") }
            }
        }
    }
}

@Composable
private fun LifePage(onMemory: () -> Unit, onLedger: () -> Unit) {
    val context = LocalContext.current
    PageFrame("生活", "安排今天，也留住走过的日子") {
        WeatherCard()
        SpaceLinkCard(
            stringResource(com.ai.assistance.operit.R.string.personal_ledger_title),
            stringResource(com.ai.assistance.operit.R.string.personal_ledger_description),
            Icons.Default.AccountBalanceWallet,
            onClick = onLedger
        )
        SpaceLinkCard("闹钟", "查看手机闹钟", Icons.Default.Alarm, onClick = { launch(context, Intent(AlarmClock.ACTION_SHOW_ALARMS)) })
        SpaceLinkCard("日历与提醒", "在日历中记录下一件事", Icons.Default.Event,
            onClick = { launch(context, Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)) })
        SpaceLinkCard("记忆库", "查阅记忆、管理当日记忆库与整理设备", Icons.Default.History, onClick = onMemory)
    }
}
private fun launch(context: Context, intent: Intent) {
    try { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    catch (_: ActivityNotFoundException) { Toast.makeText(context, "手机上没有可处理此操作的应用", Toast.LENGTH_LONG).show() }
}
