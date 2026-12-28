package com.ai.assistance.operit.ui.features.chat.webview.workspace

import android.annotation.SuppressLint
import android.net.Uri
import com.ai.assistance.operit.util.AppLogger
import android.view.MotionEvent
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlin.math.roundToInt
import androidx.compose.ui.zIndex
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.core.tools.FileContentData
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.ui.common.markdown.StreamMarkdownRenderer
import com.ai.assistance.operit.ui.common.rememberLocal
import com.ai.assistance.operit.ui.features.chat.components.rememberCompactDialogMetrics
import com.ai.assistance.operit.ui.features.chat.components.attachments.AudioAttachmentPlayer
import com.ai.assistance.operit.ui.features.chat.components.attachments.VideoAttachmentPlayer
import com.ai.assistance.operit.ui.features.chat.webview.LocalWebServer
import com.ai.assistance.operit.ui.features.chat.viewmodel.ChatViewModel
import com.ai.assistance.operit.ui.features.chat.webview.WebViewHandler
import com.ai.assistance.operit.ui.features.chat.webview.workspace.editor.CodeEditor
import com.ai.assistance.operit.ui.features.chat.webview.workspace.editor.CodeFormatter
import com.ai.assistance.operit.ui.features.chat.webview.workspace.editor.LanguageDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlinx.serialization.Serializable

/** 可序列化的位置数据类，用于持久化FAB位置 */
@Serializable
data class FabPosition(val x: Float = 0f, val y: Float = 0f)

private fun WebView.installWorkspaceTouchInterceptor() {
    setOnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> view.parent?.requestDisallowInterceptTouchEvent(true)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                view.parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        false
    }
}

private fun WebView.releaseWorkspaceWebView() {
    stopLoading()
    removeAllViews()
    destroy()
}

private fun isLocalPreviewUrl(url: String): Boolean {
    if (url.isBlank()) return false
    return runCatching {
        val uri = Uri.parse(url)
        val host = uri.host?.lowercase()
        (uri.scheme == "http" || uri.scheme == "https") &&
            (host == "localhost" || host == "127.0.0.1")
    }.getOrDefault(false)
}

private fun previewWebViewOptions(url: String): WebViewHandler.WebViewOptions {
    if (!isLocalPreviewUrl(url)) {
        return WebViewHandler.WebViewOptions()
    }
    return WebViewHandler.WebViewOptions(
        preferDesktopSite = false,
        enableWorkspaceCorsProxy = false,
        supportZoom = false,
        useWideViewPort = false,
        loadWithOverviewMode = false
    )
}

@Composable
private fun WorkspaceMarkdownPreview(
    content: String,
    modifier: Modifier = Modifier
) {
    val uriHandler = LocalUriHandler.current

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 960.dp),
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 2.dp,
                shadowElevation = 1.dp
            ) {
                StreamMarkdownRenderer(
                    content = content,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 28.dp, vertical = 24.dp),
                    textColor = MaterialTheme.colorScheme.onSurface,
                    backgroundColor = MaterialTheme.colorScheme.surface,
                    onLinkClick = { url -> uriHandler.openUri(url) }
                )
            }
        }
    }
}

/** VSCode风格的工作区管理器组件 集成了WebView预览和文件管理功能 */
@SuppressLint("ClickableViewAccessibility")
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun WorkspaceManager(
        actualViewModel: ChatViewModel,
        currentChat: ChatHistory,
        workspacePath: String,
        workspaceEnv: String? = null,
        isVisible: Boolean,
        onExportClick: (workDir: File) -> Unit
) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val webViewRefreshCounter by actualViewModel.webViewRefreshCounter.collectAsState()
    val workspaceCommandExecutionState by actualViewModel.workspaceCommandExecutionState.collectAsState()
    val coroutineScope = rememberCoroutineScope()
    val toolHandler = remember { AIToolHandler.getInstance(context) }
    val workspaceServer = remember(context) {
        LocalWebServer.getInstance(context, LocalWebServer.ServerType.WORKSPACE)
    }
    
    val isSafEnv = remember(workspaceEnv) { workspaceEnv?.startsWith("repo:", ignoreCase = true) == true }

    // 读取工作区配置：在重新进入预览界面时从磁盘刷新
    var workspaceConfig by remember(workspacePath, workspaceEnv) {
        mutableStateOf(if (isSafEnv) WorkspaceConfig() else WorkspaceConfigReader.readConfig(workspacePath))
    }

    LaunchedEffect(isVisible, workspacePath, workspaceEnv) {
        if (isVisible && !isSafEnv) {
            workspaceConfig = WorkspaceConfigReader.readConfig(workspacePath)
        }
    }

    LaunchedEffect(isVisible, workspacePath, workspaceEnv, workspaceServer, workspaceConfig.server.enabled) {
        if (!isVisible) return@LaunchedEffect

        runCatching {
            withContext(Dispatchers.IO) {
                if (workspaceConfig.server.enabled) {
                    if (!workspaceServer.isRunning()) {
                        workspaceServer.start()
                    }
                    workspaceServer.updateChatWorkspace(workspacePath, workspaceEnv)
                } else if (workspaceServer.isRunning()) {
                    workspaceServer.stop()
                }
            }
        }.onFailure { error ->
            AppLogger.e("WorkspaceManager", "Failed to prepare workspace preview server", error)
        }
    }

    // 将 webViewHandler 和 webView 实例提升到 remember 中，使其在重组中保持稳定
    val webViewHandler =
            remember(context) {
                WebViewHandler(context).apply {
                    onFileChooserRequest = { intent, callback ->
                        actualViewModel.startFileChooserForResult(intent) { resultCode, data ->
                            callback(resultCode, data)
                        }
                    }
                }
            }
    var workspaceWebView by remember { mutableStateOf<WebView?>(null) }
    var lastLoadedWorkspacePreviewUrl by remember(workspacePath, workspaceEnv) {
        mutableStateOf<String?>(null)
    }
    val workspacePreviewUrl = workspaceConfig.preview.url.ifEmpty { "http://localhost:8093" }
    val workspacePreviewOptions = remember(workspacePreviewUrl) { previewWebViewOptions(workspacePreviewUrl) }

    var canWebViewGoBack by remember { mutableStateOf(false) }
    var canWebViewGoForward by remember { mutableStateOf(false) }
    var showCommandBrowserPreview by remember(workspacePath, workspaceEnv, workspaceConfig.preview.url) {
        mutableStateOf(false)
    }
    var commandPreviewWebView by remember { mutableStateOf<WebView?>(null) }
    var lastLoadedCommandPreviewUrl by remember(workspacePath, workspaceEnv, workspaceConfig.preview.url) {
        mutableStateOf<String?>(null)
    }
    var lastHandledWebViewRefreshCounter by remember(workspacePath, workspaceEnv) {
        mutableIntStateOf(webViewRefreshCounter)
    }
    var canCommandPreviewGoBack by remember { mutableStateOf(false) }
    var canCommandPreviewGoForward by remember { mutableStateOf(false) }
    val commandPreviewUrl = workspaceConfig.preview.url
    val commandPreviewOptions = remember(commandPreviewUrl) { previewWebViewOptions(commandPreviewUrl) }

    LaunchedEffect(webViewHandler) {
        webViewHandler.onCanGoBackChanged = { canGoBack ->
            canWebViewGoBack = canGoBack
        }
        webViewHandler.onCanGoForwardChanged = { canGoForward ->
            canWebViewGoForward = canGoForward
        }
    }

    val commandPreviewHandler =
        remember(context) {
            WebViewHandler(context).apply {
                onFileChooserRequest = { intent, callback ->
                    actualViewModel.startFileChooserForResult(intent) { resultCode, data ->
                        callback(resultCode, data)
                    }
                }
            }
        }

    LaunchedEffect(commandPreviewHandler) {
        commandPreviewHandler.onCanGoBackChanged = { canGoBack ->
            canCommandPreviewGoBack = canGoBack
        }
        commandPreviewHandler.onCanGoForwardChanged = { canGoForward ->
            canCommandPreviewGoForward = canGoForward
        }
    }

    // 文件管理和标签状态 - 使用内存态，避免编辑大文件时频繁持久化整份内容
    var showFileManager by remember { mutableStateOf(false) }
    var tabs by remember(workspacePath, workspaceEnv) { mutableStateOf(WorkspaceEditorTabs()) }
    val openFiles = tabs.files
    val currentFileIndex = tabs.active
    var filePreviewStates by remember(workspacePath, workspaceEnv) { mutableStateOf(mapOf<WorkspaceFileLocation, Boolean>()) }
    var savingFiles by remember(workspacePath, workspaceEnv) { mutableStateOf(emptySet<WorkspaceFileLocation>()) }
    val editorScope = key(workspacePath, workspaceEnv) { rememberCoroutineScope() }
    val isBrowserPreviewVisible =
        isVisible && currentFileIndex == -1 && workspaceConfig.preview.type == "browser"
    val isCommandPreviewVisible =
        isVisible &&
            currentFileIndex == -1 &&
            workspaceConfig.preview.type != "browser" &&
            showCommandBrowserPreview &&
            commandPreviewUrl.isNotEmpty()
    val activePreviewWebView =
        when {
            isBrowserPreviewVisible -> workspaceWebView
            isCommandPreviewVisible -> commandPreviewWebView
            else -> null
        }
    val activePreviewCanGoBack =
        when {
            isBrowserPreviewVisible -> canWebViewGoBack
            isCommandPreviewVisible -> canCommandPreviewGoBack
            else -> false
        }
    val activePreviewCanGoForward =
        when {
            isBrowserPreviewVisible -> canWebViewGoForward
            isCommandPreviewVisible -> canCommandPreviewGoForward
            else -> false
        }
    
    // 控制可展开FAB的菜单状态
    var isFabMenuExpanded by remember { mutableStateOf(false) }

    var showRenameWorkspaceDialog by remember { mutableStateOf(false) }
    var renameWorkspaceInput by remember(workspacePath) { mutableStateOf(File(workspacePath).name) }
    var renameWorkspaceError by remember { mutableStateOf<String?>(null) }
    var isRenamingWorkspace by remember { mutableStateOf(false) }
    val canRenameWorkspace by remember(workspacePath, workspaceEnv) {
        mutableStateOf(
            !isSafEnv &&
                runCatching {
                    val workspaceRoot = File(context.filesDir, "workspace").canonicalFile
                    File(workspacePath).canonicalFile.parentFile?.canonicalFile == workspaceRoot
                }.getOrDefault(false)
        )
    }
    
    // 解绑确认对话框状态
    var showUnbindConfirmDialog by remember(currentChat.id, workspacePath, workspaceEnv) { mutableStateOf(false) }
    
    // 关闭文件确认对话框状态
    var fileToClose by remember(workspacePath, workspaceEnv) { mutableStateOf<WorkspaceFileLocation?>(null) }
    
    // 当前活动的编辑器引用
    var activeEditor by remember(workspacePath, workspaceEnv) { mutableStateOf<com.ai.assistance.operit.ui.features.chat.webview.workspace.editor.NativeCodeEditor?>(null) }
    val density = LocalDensity.current
    val isImeVisible = WindowInsets.ime.getBottom(density) > 0

    LaunchedEffect(isImeVisible) {
        if (isImeVisible) {
            isFabMenuExpanded = false
        }
    }

    // 监听WebView刷新计数器变化并触发刷新
    LaunchedEffect(
        webViewRefreshCounter,
        isBrowserPreviewVisible,
        isCommandPreviewVisible,
        workspaceWebView,
        commandPreviewWebView
    ) {
        if (webViewRefreshCounter <= lastHandledWebViewRefreshCounter) {
            return@LaunchedEffect
        }

        lastHandledWebViewRefreshCounter = webViewRefreshCounter
        AppLogger.d("WorkspaceManager", "WebView refresh triggered, counter: $webViewRefreshCounter")

        // 仅处理新的刷新事件，避免重新进入页面时把旧计数误判成一次刷新。
        kotlinx.coroutines.delay(100)
        when {
            isBrowserPreviewVisible -> workspaceWebView?.reload()
            isCommandPreviewVisible -> commandPreviewWebView?.reload()
        }
    }

    // 当工作区可见时，检查文件更新
    LaunchedEffect(isVisible, workspacePath, workspaceEnv) {
        if (isVisible) {
            val updatedFiles = tabs.files.map { fileInfo ->
                if (fileInfo.location.environment != null || fileInfo.location in tabs.dirty) return@map fileInfo
                val currentFile = File(fileInfo.path)
                if (currentFile.exists() && currentFile.lastModified() > fileInfo.lastModified) {
                    if (fileInfo.isReadOnlyPreview) {
                        return@map fileInfo.copy(lastModified = currentFile.lastModified())
                    }

                    // 文件已在外部被修改，重新加载内容
                    val tool = fileInfo.location.readText()
                    val result = toolHandler.executeTool(tool)
                    if (result.success && result.result is FileContentData) {
                        val newContent = (result.result as FileContentData).content
                        
                        // 返回更新后的文件信息
                        fileInfo.copy(
                            content = newContent,
                            lastModified = currentFile.lastModified()
                        )
                    } else {
                        fileInfo // 加载失败，保留旧信息
                    }
                } else {
                    fileInfo // 文件未更改
                }
            }
            tabs = tabs.copy(files = updatedFiles)
        }
    }

    LaunchedEffect(
        isVisible,
        isSafEnv,
        workspacePath,
        workspaceEnv,
        workspaceConfig.preview.type,
        currentFileIndex,
        workspaceWebView
    ) {
        if (!isVisible || isSafEnv) {
            return@LaunchedEffect
        }

        WorkspacePreviewRefreshBus.events.collect { event ->
            val isSameWorkspace = event.workspacePath == workspacePath
            val isSameEnvironment =
                event.workspaceEnv?.trim().orEmpty().equals(
                    workspaceEnv?.trim().orEmpty(),
                    ignoreCase = true
                )
            val shouldRefreshBrowserPreview =
                currentFileIndex == -1 && workspaceConfig.preview.type == "browser"

            if (!isSameWorkspace || !isSameEnvironment || !shouldRefreshBrowserPreview) {
                return@collect
            }

            AppLogger.d(
                "WorkspaceManager",
                "Workspace preview refresh requested by ${event.source}: ${event.affectedPaths.joinToString()}"
            )
            workspaceWebView?.reload()
        }
    }
    
    fun saveFile(location: WorkspaceFileLocation, closeOnSuccess: Boolean = false) {
        val target = if (closeOnSuccess) fileToClose else tabs.files.getOrNull(tabs.active)?.location
        if (target != location || location !in tabs.dirty || location in savingFiles) return
        // The button may still be composed with the previous text when the click arrives.
        val snapshot = tabs.files.firstOrNull { it.location == location } ?: return
        if (snapshot.isReadOnlyPreview) return
        savingFiles = savingFiles + location
        editorScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { toolHandler.executeTool(snapshot.writeEditedText()) }
                if (!result.success) {
                    actualViewModel.showToast(result.error?.takeIf { it.isNotBlank() } ?: context.getString(R.string.save_failed))
                    return@launch
                }
                val shouldClose = closeOnSuccess && fileToClose == location
                val updated = tabs.afterSave(snapshot, result, shouldClose)
                if (updated === tabs) return@launch
                tabs = updated
                if (shouldClose) fileToClose = null
                if (snapshot.isHtml && filePreviewStates[location] == true &&
                    location.environment == workspaceEnv?.takeUnless { it.isBlank() || it == "android" } &&
                    File(snapshot.path).toPath().normalize().startsWith(File(workspacePath).toPath().normalize())) {
                    actualViewModel.refreshWebView()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                actualViewModel.showToast(e.localizedMessage ?: context.getString(R.string.save_failed))
            } finally {
                savingFiles = savingFiles - location
            }
        }
    }

    fun closeFile(location: WorkspaceFileLocation) {
        if (location in tabs.dirty) fileToClose = location else tabs = tabs.close(location)
    }

    fun togglePreview(location: WorkspaceFileLocation) {
        filePreviewStates = filePreviewStates + (location to !(filePreviewStates[location] ?: false))
    }

    fun openFile(fileInfo: OpenFileInfo) {
        if (tabs.files.none { it.location == fileInfo.location }) {
            filePreviewStates = filePreviewStates + (fileInfo.location to fileInfo.isHtml)
        }
        tabs = tabs.open(fileInfo)
    }

    // 新的布局根节点，使用Box来支持FAB和底部面板的覆盖
    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .imePadding()
    ) {
        BackHandler(enabled = activePreviewCanGoBack) {
            if (activePreviewCanGoBack) {
                try {
                    activePreviewWebView?.goBack()
                } catch (e: Exception) {
                    AppLogger.e("WorkspaceManager", "Failed to navigate WebView back", e)
                }
            }
        }

        Column(modifier = Modifier.fillMaxSize()) {
            // 整合后的顶部栏：标签 + 动态操作
            Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.95f),
                    shadowElevation = 2.dp,
                    modifier = Modifier.zIndex(1f) // 强制将标签栏置于顶层，防止被WebView覆盖
            ) {
                Row(
                        modifier = Modifier.fillMaxWidth().padding(start = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                ) {
                    // 文件标签栏
                    Row(modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                        // 预览标签
                        VSCodeTab(
                                title = stringResource(R.string.workspace_preview),
                                icon = Icons.Default.Visibility,
                                isActive = currentFileIndex == -1,
                                isUnsaved = false,
                                onClose = null,
                                onClick = { tabs = tabs.copy(active = -1) }
                        )

                        // 打开的文件标签
                        openFiles.forEachIndexed { index, fileInfo ->
                            val source = fileInfo.linuxSource ?: fileInfo.location.environment ?: "Android"
                            val samePath = openFiles.filter { it.path == fileInfo.path }
                            val repeatedBookmark = fileInfo.safSource != null && samePath.count { it.environment == fileInfo.environment } > 1
                            VSCodeTab(
                                    title = when {
                                        repeatedBookmark -> "${fileInfo.name} ($source · ${index + 1})"
                                        samePath.size > 1 -> "${fileInfo.name} ($source)"
                                        else -> fileInfo.name
                                    },
                                    icon = getFileIcon(fileInfo.name), // 使用统一的 getFileIcon
                                    isActive = currentFileIndex == index,
                                    isUnsaved = fileInfo.location in tabs.dirty,
                                    onClose = { closeFile(fileInfo.location) },
                                    onClick = { tabs = tabs.copy(active = index) }
                            )
                        }
                    }

                    // 动态操作区域
                    val currentFile = openFiles.getOrNull(currentFileIndex)

                    // 保存按钮
                    if (currentFile != null && currentFile.location in tabs.dirty) {
                        IconButton(
                            enabled = currentFile.location !in savingFiles,
                            onClick = { saveFile(currentFile.location) },
                            modifier = Modifier.size(40.dp)
                        ) {
                            Icon(
                                Icons.Default.Save,
                                contentDescription = "Save File"
                            )
                        }
                    }

                    if (currentFile != null && (currentFile.isHtml || currentFile.isMarkdown)) {
                        val isPreview = filePreviewStates[currentFile.location] ?: false
                        IconButton(
                                onClick = { togglePreview(currentFile.location) },
                                // 限制按钮大小，使其与标签高度(40.dp)保持一致，防止撑开父布局
                                modifier = Modifier.size(40.dp)
                        ) {
                            Icon(
                                    if (isPreview) Icons.Default.Edit else Icons.Default.Visibility,
                                    contentDescription = "Toggle Preview"
                            )
                        }
                    } else if (isBrowserPreviewVisible || isCommandPreviewVisible) {
                        IconButton(
                            onClick = { activePreviewWebView?.goBack() },
                            enabled = activePreviewCanGoBack,
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                Icons.Default.ChevronLeft,
                                contentDescription = stringResource(R.string.web_session_back),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        IconButton(
                            onClick = { activePreviewWebView?.goForward() },
                            enabled = activePreviewCanGoForward,
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                Icons.Default.ChevronRight,
                                contentDescription = stringResource(R.string.web_session_forward),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        IconButton(
                            onClick = { activePreviewWebView?.reload() },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                Icons.Default.Refresh,
                                contentDescription = stringResource(R.string.web_session_refresh),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        if (isCommandPreviewVisible) {
                            IconButton(
                                onClick = { showCommandBrowserPreview = false },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = stringResource(R.string.workspace_close_preview),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }

            // 主内容区域
            Box(
                    modifier =
                            Modifier.weight(1f)
                                    .background(MaterialTheme.colorScheme.surface) // 添加背景色防止闪烁
            ) {
                when {
                    // 显示WebView预览（仅当preview类型为browser时）
                    currentFileIndex == -1 && workspaceConfig.preview.type == "browser" -> {
                        key(workspacePath, workspaceEnv) {
                            AndroidView(
                                    factory = { androidContext ->
                                        WebView(androidContext).apply {
                                            installWorkspaceTouchInterceptor()
                                            webViewHandler.configureWebView(
                                                this,
                                                WebViewHandler.WebViewMode.WORKSPACE,
                                                "workspace_preview_webview",
                                                workspacePreviewOptions
                                            )
                                            loadUrl(workspacePreviewUrl)
                                            workspaceWebView = this
                                            webViewHandler.currentWebView = this
                                            lastLoadedWorkspacePreviewUrl = workspacePreviewUrl
                                        }
                                    },
                                    update = { view ->
                                        workspaceWebView = view
                                        webViewHandler.currentWebView = view
                                        if (lastLoadedWorkspacePreviewUrl != workspacePreviewUrl) {
                                            view.loadUrl(workspacePreviewUrl)
                                            lastLoadedWorkspacePreviewUrl = workspacePreviewUrl
                                        }
                                    },
                                    onRelease = { view ->
                                        if (workspaceWebView === view) {
                                            workspaceWebView = null
                                        }
                                        if (webViewHandler.currentWebView === view) {
                                            webViewHandler.currentWebView = null
                                        }
                                        canWebViewGoBack = false
                                        canWebViewGoForward = false
                                        lastLoadedWorkspacePreviewUrl = null
                                        view.releaseWorkspaceWebView()
                                    },
                                    modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                    // 显示命令按钮界面（当preview类型不是browser时）
                    currentFileIndex == -1 && workspaceConfig.preview.type != "browser" -> {
                        if (isCommandPreviewVisible) {
                            key(workspacePath, workspaceEnv, commandPreviewUrl) {
                                AndroidView(
                                    factory = { androidContext ->
                                        WebView(androidContext).apply {
                                            installWorkspaceTouchInterceptor()
                                            commandPreviewHandler.configureWebView(
                                                this,
                                                WebViewHandler.WebViewMode.WORKSPACE,
                                                "workspace_preview_${workspacePath.hashCode()}",
                                                commandPreviewOptions
                                            )
                                            loadUrl(commandPreviewUrl)
                                            commandPreviewWebView = this
                                            commandPreviewHandler.currentWebView = this
                                            lastLoadedCommandPreviewUrl = commandPreviewUrl
                                        }
                                    },
                                    update = { webView ->
                                        commandPreviewWebView = webView
                                        commandPreviewHandler.currentWebView = webView
                                        if (lastLoadedCommandPreviewUrl != commandPreviewUrl) {
                                            webView.loadUrl(commandPreviewUrl)
                                            lastLoadedCommandPreviewUrl = commandPreviewUrl
                                        }
                                        webView.requestFocus()
                                    },
                                    onRelease = { webView ->
                                        if (commandPreviewWebView === webView) {
                                            commandPreviewWebView = null
                                        }
                                        if (commandPreviewHandler.currentWebView === webView) {
                                            commandPreviewHandler.currentWebView = null
                                        }
                                        canCommandPreviewGoBack = false
                                        canCommandPreviewGoForward = false
                                        lastLoadedCommandPreviewUrl = null
                                        webView.releaseWorkspaceWebView()
                                    },
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        } else {
                            CommandButtonsView(
                                config = workspaceConfig,
                                workspacePath = workspacePath,
                                onCommandExecute = { command ->
                                    // 在专属会话中执行命令
                                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                                        actualViewModel.executeCommandInWorkspace(command, workspacePath)
                                    } else {
                                        // 对于旧版本Android，显示不支持提示
                                        AppLogger.w("WorkspaceManager", "Terminal features require Android 8.0+")
                                    }
                                },
                                onOpenBrowserPreview = {
                                    showCommandBrowserPreview = true
                                }
                            )
                        }
                    }
                    // 显示打开的文件
                    currentFileIndex in openFiles.indices -> key(openFiles[currentFileIndex].location) {
                        val fileInfo = openFiles[currentFileIndex]
                        val isPreviewMode = filePreviewStates[fileInfo.location] ?: false

                        when {
                            // 图片文件：显示图片预览
                            fileInfo.isImage -> {
                                val previewFileState by rememberWorkspacePreviewFileState(
                                    fileInfo = fileInfo,
                                    toolHandler = toolHandler
                                )
                                val previewUri = remember(previewFileState.file?.absolutePath) {
                                    workspacePreviewUriFromFile(previewFileState.file)
                                }

                                WorkspaceImagePreview(
                                    fileName = fileInfo.name,
                                    previewUri = previewUri,
                                    isSourceLoading = previewFileState.loading,
                                    errorMessage = previewFileState.errorMessage,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                            fileInfo.isAudio -> {
                                val previewFileState by rememberWorkspacePreviewFileState(
                                    fileInfo = fileInfo,
                                    toolHandler = toolHandler
                                )
                                val previewUri = remember(previewFileState.file?.absolutePath) {
                                    workspacePreviewUriFromFile(previewFileState.file)
                                }

                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(16.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (previewFileState.loading) {
                                        CircularProgressIndicator()
                                    } else if (previewUri != null) {
                                        AudioAttachmentPlayer(
                                            uri = previewUri,
                                            modifier = Modifier.fillMaxWidth(),
                                            autoPlay = false
                                        )
                                    } else {
                                        Text(
                                            text = previewFileState.errorMessage
                                                ?: context.getString(R.string.cannot_open_file, fileInfo.name),
                                            style = MaterialTheme.typography.bodyMedium,
                                            textAlign = TextAlign.Center
                                        )
                                    }
                                }
                            }
                            fileInfo.isVideo -> {
                                val previewFileState by rememberWorkspacePreviewFileState(
                                    fileInfo = fileInfo,
                                    toolHandler = toolHandler
                                )
                                val previewUri = remember(previewFileState.file?.absolutePath) {
                                    workspacePreviewUriFromFile(previewFileState.file)
                                }

                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(Color.Black)
                                        .padding(16.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (previewFileState.loading) {
                                        CircularProgressIndicator(color = Color.White)
                                    } else if (previewUri != null) {
                                        VideoAttachmentPlayer(
                                            uri = previewUri,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = 180.dp, max = 420.dp),
                                            autoPlay = false
                                        )
                                    } else {
                                        Text(
                                            text = previewFileState.errorMessage
                                                ?: context.getString(R.string.cannot_open_file, fileInfo.name),
                                            color = Color.White,
                                            style = MaterialTheme.typography.bodyMedium,
                                            textAlign = TextAlign.Center
                                        )
                                    }
                                }
                            }
                            fileInfo.isReadOnlyDocumentPreviewable -> {
                                WorkspaceReadOnlyDocumentPreview(
                                    fileInfo = fileInfo,
                                    toolHandler = toolHandler,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                            fileInfo.isMarkdown && isPreviewMode -> {
                                WorkspaceMarkdownPreview(
                                    content = fileInfo.content,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                            // HTML文件的预览模式：使用WebView
                            fileInfo.isHtml && isPreviewMode -> {
                                AndroidView(
                                        factory = { context ->
                                            WebView(context).apply {
                                                installWorkspaceTouchInterceptor()
                                                webViewHandler.configureWebView(this, WebViewHandler.WebViewMode.WORKSPACE, "workspace_file_preview_${fileInfo.location.cacheId()}")
                                            }
                                         },
                                        update = { webView ->
                                            val baseUrl = if (fileInfo.location.environment == null) "file://${File(fileInfo.path).parent}/" else null
                                            webView.loadDataWithBaseURL(
                                                    baseUrl,
                                                    fileInfo.content, // 使用最新的文件内容
                                                    "text/html",
                                                    "UTF-8",
                                                    null
                                            )
                                        },
                                        onRelease = { webView ->
                                            webView.releaseWorkspaceWebView()
                                        },
                                        modifier = Modifier.fillMaxSize()
                                )
                            }
                            // 其他所有情况：使用CodeEditor
                            else -> {
                                val fileLanguage = LanguageDetector.detectLanguage(fileInfo.name)
                                CodeEditor(
                                        code = fileInfo.content,
                                        language = fileLanguage,
                                        onCodeChange = { newContent ->
                                            tabs = tabs.edit(fileInfo.location, newContent)
                                        },
                                        modifier = Modifier.fillMaxSize(),
                                        editorRef = { editor -> activeEditor = editor } // 传递editor引用
                                )
                            }
                        }
                    }
                }
            }
        }

        // 从底部弹出的文件管理器面板
        if (showFileManager) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.5f))
                    .clickable { showFileManager = false }
            )
            
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.6f)
                    .align(Alignment.BottomCenter),
                color = MaterialTheme.colorScheme.surface,
                shadowElevation = 8.dp,
                shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
            ) {
                Column {
                    // 文件管理器标题栏
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(context.getString(R.string.file_browser), style = MaterialTheme.typography.titleMedium)
                        IconButton(onClick = { showFileManager = false }) {
                            Icon(Icons.Default.Close, contentDescription = context.getString(R.string.close))
                        }
                    }

                    HorizontalDivider()

                    // 嵌入文件浏览器组件
                    key(workspacePath, workspaceEnv) {
                        FileBrowser(
                            initialPath = workspacePath,
                            environment = workspaceEnv,
                            onCancel = { showFileManager = false },
                            isManageMode = true,
                            onFileOpen = { fileInfo ->
                                openFile(fileInfo)
                                showFileManager = false
                            }
                        )
                    }
                }
            }
        }
        
        // 键盘弹起时隐藏工作区悬浮菜单，避免遮挡编辑区与输入区域
        if (!isImeVisible) {
            ExpandableFabMenu(
                isExpanded = isFabMenuExpanded,
                onToggle = { isFabMenuExpanded = !isFabMenuExpanded },
                exportEnabled = workspaceConfig.export.enabled && !isSafEnv,
                onExportClick = {
                    if (!isSafEnv) {
                        onExportClick(File(workspacePath))
                    }
                },
                onFileManagerClick = { showFileManager = true },
                onUndoClick = { activeEditor?.undo() },
                onRedoClick = { activeEditor?.redo() },
                onFormatClick = {
                    // 格式化当前文件
                    val currentFile = openFiles.getOrNull(currentFileIndex)
                    if (currentFile != null) {
                        val language = LanguageDetector.detectLanguage(currentFile.name)
                        val formattedCode = CodeFormatter.format(currentFile.content, language)
                        
                        // 更新文件内容
                        tabs = tabs.edit(currentFile.location, formattedCode)

                        // 更新编辑器显示
                        activeEditor?.replaceAllText(formattedCode)
                        
                    }
                    isFabMenuExpanded = false
                },
                onUnbindClick = { 
                    showUnbindConfirmDialog = true
                    isFabMenuExpanded = false
                },
                renameEnabled = canRenameWorkspace,
                onRenameWorkspaceClick = {
                    if (tabs.dirty.isNotEmpty()) {
                        actualViewModel.showToast(context.getString(R.string.workspace_rename_save_first))
                    } else {
                        renameWorkspaceInput = File(workspacePath).name
                        renameWorkspaceError = null
                        showRenameWorkspaceDialog = true
                    }
                    isFabMenuExpanded = false
                },
                canFormat = openFiles.getOrNull(currentFileIndex)?.let { file ->
                    val language = LanguageDetector.detectLanguage(file.name).lowercase()
                    language in listOf("javascript", "js", "css", "html", "htm")
                } ?: false
            )
        }
        
        // 解绑确认对话框
        if (showUnbindConfirmDialog) {
            val displayedDirty = tabs.dirty
            val displayedSaves = savingFiles
            AlertDialog(
                onDismissRequest = { showUnbindConfirmDialog = false },
                title = { Text(context.getString(R.string.unbind_workspace_title)) },
                text = {
                    Column {
                        Text(context.getString(R.string.unbind_workspace_confirm))
                        if (displayedSaves.isNotEmpty()) Text(context.getString(R.string.config_saving))
                        if (displayedDirty.isNotEmpty()) {
                            Text(context.getString(R.string.user_md_unsaved_title))
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            if (displayedDirty != tabs.dirty || displayedSaves != savingFiles) return@TextButton
                            actualViewModel.unbindChatFromWorkspace(currentChat.id)
                            showUnbindConfirmDialog = false
                        }
                    ) {
                        val label = when {
                            displayedSaves.isNotEmpty() -> R.string.unbind
                            displayedDirty.isNotEmpty() -> R.string.dont_save
                            else -> R.string.confirm_action
                        }
                        Text(context.getString(label))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showUnbindConfirmDialog = false }) {
                        Text(context.getString(R.string.cancel))
                    }
                }
            )
        }

        if (showRenameWorkspaceDialog) {
            AlertDialog(
                onDismissRequest = {
                    if (!isRenamingWorkspace) {
                        showRenameWorkspaceDialog = false
                        renameWorkspaceError = null
                    }
                },
                title = { Text(context.getString(R.string.workspace_rename_title)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedTextField(
                            value = renameWorkspaceInput,
                            onValueChange = {
                                renameWorkspaceInput = it
                                renameWorkspaceError = null
                            },
                            label = { Text(context.getString(R.string.file_dialog_new_name)) },
                            singleLine = true,
                            isError = renameWorkspaceError != null,
                            supportingText = {
                                renameWorkspaceError?.let { Text(it) }
                            }
                        )
                        Text(
                            text = context.getString(R.string.workspace_rename_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !isRenamingWorkspace,
                        onClick = {
                            if (tabs.dirty.isNotEmpty()) {
                                renameWorkspaceError =
                                    context.getString(R.string.workspace_rename_save_first)
                                return@TextButton
                            }
                            isRenamingWorkspace = true
                            coroutineScope.launch {
                                runCatching {
                                    actualViewModel.renameWorkspace(
                                        chatId = currentChat.id,
                                        newWorkspaceName = renameWorkspaceInput
                                    )
                                }.onSuccess { result ->
                                    actualViewModel.showToast(
                                        context.getString(
                                            R.string.workspace_rename_success,
                                            result.workspaceName
                                        )
                                    )
                                    showRenameWorkspaceDialog = false
                                    renameWorkspaceError = null
                                }.onFailure { error ->
                                    renameWorkspaceError =
                                        error.message
                                            ?: context.getString(R.string.workspace_rename_failed)
                                }
                                isRenamingWorkspace = false
                            }
                        }
                    ) {
                        Text(context.getString(R.string.confirm_action))
                    }
                },
                dismissButton = {
                    TextButton(
                        enabled = !isRenamingWorkspace,
                        onClick = {
                            showRenameWorkspaceDialog = false
                            renameWorkspaceError = null
                        }
                    ) {
                        Text(context.getString(R.string.cancel))
                    }
                }
            )
        }
        
        // 关闭文件确认对话框
        if (fileToClose != null) {
            val file = openFiles.firstOrNull { it.location == fileToClose }
            if (file != null) {
                val displayedSaving = file.location in savingFiles
                AlertDialog(
                    onDismissRequest = { fileToClose = null },
                    title = { Text(context.getString(R.string.save_changes_question)) },
                    text = {
                        if (displayedSaving) {
                            Column {
                                Text(context.getString(R.string.config_saving))
                                Text(context.getString(R.string.user_md_unsaved_title))
                            }
                        } else {
                            Text(context.getString(R.string.file_modified_save_prompt, file.name))
                        }
                    },
                    confirmButton = {
                        TextButton(
                            enabled = file.location !in savingFiles,
                            onClick = { saveFile(file.location, closeOnSuccess = true) }
                        ) {
                            Text(context.getString(R.string.save))
                        }
                    },
                    dismissButton = {
                        Row {
                            TextButton(onClick = { fileToClose = null }) {
                                Text(context.getString(R.string.cancel))
                            }
                            TextButton(
                                onClick = {
                                    if (fileToClose != file.location || displayedSaving != (file.location in savingFiles)) return@TextButton
                                    tabs = tabs.close(file.location)
                                    fileToClose = null
                                }
                            ) {
                                Text(context.getString(if (displayedSaving) R.string.close else R.string.dont_save))
                            }
                        }
                    }
                )
            }
        }

        val commandDialogState = workspaceCommandExecutionState
        if (commandDialogState != null &&
            commandDialogState.workspacePath == workspacePath &&
            commandDialogState.isVisible
        ) {
            WorkspaceCommandExecutionDialog(
                state = commandDialogState,
                onClose = { actualViewModel.dismissWorkspaceCommandExecutionDialog(workspacePath) },
                onCancel = {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        actualViewModel.cancelWorkspaceCommandExecution()
                    }
                },
                onCopyOutput = { output ->
                    clipboardManager.setText(AnnotatedString(output))
                    actualViewModel.showToast(context.getString(R.string.copied_to_clipboard))
                }
            )
        }
    }
}

@Composable
private fun WorkspaceCommandExecutionDialog(
    state: WorkspaceCommandExecutionState,
    onClose: () -> Unit,
    onCancel: () -> Unit,
    onCopyOutput: (String) -> Unit
) {
    val listState = rememberLazyListState()
    val outputText = remember(state.outputEntries) {
        state.outputEntries.joinToString(separator = "\n")
    }

    LaunchedEffect(state.outputEntries.size) {
        if (state.outputEntries.isNotEmpty()) {
            listState.animateScrollToItem(state.outputEntries.lastIndex)
        }
    }

    val dialogMetrics = rememberCompactDialogMetrics()
    val outerPadding = if (dialogMetrics.isCompact) 8.dp else 20.dp
    val contentPadding = if (dialogMetrics.isCompact) 16.dp else 20.dp
    val outputMinHeight = if (dialogMetrics.isCompact) 96.dp else 180.dp
    val outputMaxHeight = if (dialogMetrics.isCompact) 220.dp else 360.dp
    val surfaceModifier =
        Modifier
            .fillMaxWidth()
            .padding(outerPadding)
            .let { base ->
                if (dialogMetrics.isCompact) {
                    base.heightIn(max = dialogMetrics.maxHeight - outerPadding * 2)
                } else {
                    base
                }
            }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)
    ) {
        Surface(
            modifier = surfaceModifier,
            shape = RoundedCornerShape(20.dp),
            tonalElevation = 8.dp
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(contentPadding),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = state.commandLabel,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = state.commandText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = stringResource(
                        if (!state.isRunning) {
                            R.string.workspace_command_finished
                        } else if (state.isCancelling) {
                            R.string.workspace_command_cancelling
                        } else {
                            R.string.workspace_command_running
                        }
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
                if (state.isRunning) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Surface(
                    modifier =
                        if (dialogMetrics.isCompact) {
                            Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .heightIn(min = outputMinHeight, max = outputMaxHeight)
                        } else {
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = outputMinHeight, max = outputMaxHeight)
                        },
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                ) {
                    if (state.outputEntries.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(16.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(
                                    if (state.isRunning) {
                                        R.string.workspace_command_waiting_output
                                    } else {
                                        R.string.workspace_command_no_output
                                    }
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }
                    } else {
                        SelectionContainer {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(16.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                itemsIndexed(
                                    items = state.outputEntries,
                                    key = { index, _ -> index }
                                ) { _, line ->
                                    Text(
                                        text = line.ifEmpty { " " },
                                        modifier = Modifier.fillMaxWidth(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    if (state.isRunning) {
                        TextButton(onClick = onClose) {
                            Text(stringResource(R.string.workspace_command_hide))
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        TextButton(
                            onClick = onCancel,
                            enabled = !state.isCancelling
                        ) {
                            Text(stringResource(R.string.cancel))
                        }
                    } else {
                        TextButton(
                            onClick = { onCopyOutput(outputText) },
                            enabled = state.outputEntries.isNotEmpty()
                        ) {
                            Text(stringResource(R.string.copy_result))
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        TextButton(onClick = onClose) {
                            Text(stringResource(R.string.confirm))
                        }
                    }
                }
            }
        }
    }
}

@SuppressLint("UnusedBoxWithConstraintsScope")
@Composable
fun ExpandableFabMenu(
    isExpanded: Boolean,
    onToggle: () -> Unit,
    exportEnabled: Boolean = true,
    onExportClick: () -> Unit,
    onFileManagerClick: () -> Unit,
    onUndoClick: () -> Unit,
    onRedoClick: () -> Unit,
    onFormatClick: () -> Unit,
    onUnbindClick: () -> Unit,
    renameEnabled: Boolean = false,
    onRenameWorkspaceClick: () -> Unit,
    canFormat: Boolean = false
) {
    val context = LocalContext.current
    
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize()
    ) {
        val density = LocalDensity.current
        val maxWidthPx = with(density) { maxWidth.toPx() }
        val maxHeightPx = with(density) { maxHeight.toPx() }
        
        // 使用 rememberLocal 持久化FAB位置，默认为null表示使用默认右下角位置
        var fabPosition by rememberLocal<FabPosition?>("fab_menu_offset", null)
        
        // 计算实际的显示位置：如果没有自定义位置，使用右下角
        val actualX = fabPosition?.x ?: 0f
        val actualY = fabPosition?.y ?: 0f
        
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp)
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .offset { IntOffset(actualX.roundToInt(), actualY.roundToInt()) }
                    .pointerInput(Unit) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            val currentPos = fabPosition ?: FabPosition(0f, 0f)
                            val paddingPx = with(density) { 16.dp.toPx() }
                            fabPosition = FabPosition(
                                x = (currentPos.x + dragAmount.x).coerceIn(
                                    -(maxWidthPx - paddingPx * 2 - 100f),
                                    0f
                                ),
                                y = (currentPos.y + dragAmount.y).coerceIn(
                                    -(maxHeightPx - paddingPx * 2 - 100f),
                                    0f
                                )
                            )
                        }
                    },
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.Bottom
            ) {
        // 展开的菜单项
        if (isExpanded) {
            FabMenuItem(icon = Icons.Default.Undo, text = context.getString(R.string.undo), onClick = onUndoClick)
            Spacer(modifier = Modifier.height(12.dp))
            FabMenuItem(icon = Icons.Default.Redo, text = context.getString(R.string.redo), onClick = onRedoClick)
            Spacer(modifier = Modifier.height(12.dp))
            if (canFormat) {
                FabMenuItem(icon = Icons.Default.AutoFixHigh, text = context.getString(R.string.format_code), onClick = onFormatClick)
                Spacer(modifier = Modifier.height(12.dp))
            }
            FabMenuItem(icon = Icons.Default.Folder, text = context.getString(R.string.files), onClick = onFileManagerClick)
            Spacer(modifier = Modifier.height(12.dp))
            if (exportEnabled) {
                FabMenuItem(icon = Icons.Default.Upload, text = context.getString(R.string.export), onClick = onExportClick)
                Spacer(modifier = Modifier.height(12.dp))
            }
            if (renameEnabled) {
                FabMenuItem(
                    icon = Icons.Default.Edit,
                    text = context.getString(R.string.workspace_rename_action),
                    onClick = onRenameWorkspaceClick
                )
                Spacer(modifier = Modifier.height(12.dp))
            }
            FabMenuItem(icon = Icons.Default.LinkOff, text = context.getString(R.string.unbind), onClick = onUnbindClick)
            Spacer(modifier = Modifier.height(16.dp))
        }

        // 主切换按钮
        FloatingActionButton(
            onClick = onToggle,
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary
        ) {
            Icon(
                imageVector = if (isExpanded) Icons.Default.Close else Icons.Default.MoreVert,
                contentDescription = if (isExpanded) stringResource(R.string.workspace_close_menu) else stringResource(R.string.workspace_open_menu)
            )
        }
            }
        }
    }
}

@Composable
fun FabMenuItem(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            shadowElevation = 2.dp,
            modifier = Modifier.clickable(onClick = onClick)
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }
        FloatingActionButton(
            onClick = onClick,
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 0.dp)
        ) {
            Icon(imageVector = icon, contentDescription = text)
        }
    }
}

/** VSCode风格的标签组件 */
@Composable
fun VSCodeTab(
        title: String,
        icon: androidx.compose.ui.graphics.vector.ImageVector,
        isActive: Boolean,
        isUnsaved: Boolean,
        onClose: (() -> Unit)? = null,
        onClick: () -> Unit
) {
    val backgroundColor =
            if (isActive) MaterialTheme.colorScheme.surface else Color.Transparent // 非活动标签背景透明

    val contentColor =
            if (isActive) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant

    val bottomBorderColor = if (isActive) contentColor else Color.Transparent

    Box(
            modifier =
                    Modifier.height(40.dp) // 增加高度
                            .background(
                                    backgroundColor,
                                    shape = RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)
                            )
                            .clickable(onClick = onClick)
    ) {
        Column(
                modifier = Modifier.fillMaxHeight(),
                horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                    modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = contentColor
                )

                Spacer(modifier = Modifier.width(8.dp))

                Text(
                        text = title,
                        color = contentColor,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                )

                if (onClose != null) {
                    Spacer(modifier = Modifier.width(8.dp))
                    IconButton(
                        onClick = onClose,
                        modifier = Modifier.size(22.dp).padding(2.dp)
                    ) {
                        if (isUnsaved) {
                            Icon(
                                Icons.Filled.FiberManualRecord,
                                contentDescription = stringResource(R.string.workspace_unsaved),
                                modifier = Modifier.size(8.dp),
                                tint = contentColor.copy(alpha = 0.9f)
                            )
                        } else {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = stringResource(R.string.workspace_close),
                                modifier = Modifier.size(14.dp),
                                tint = contentColor.copy(alpha = 0.7f)
                            )
                        }
                    }
                } else {
                    Spacer(modifier = Modifier.width(4.dp)) // 保持对齐
                }
            }
            // 活动标签下划线
            Box(modifier = Modifier.fillMaxWidth().height(2.dp).background(bottomBorderColor))
        }
    }
}

/**
 * 命令按钮视图组件
 * 用于非 browser 类型的预览界面，显示 config.json 中定义的命令按钮
 */
@Composable
fun CommandButtonsView(
    config: WorkspaceConfig,
    workspacePath: String,
    onCommandExecute: (CommandConfig) -> Unit,
    onOpenBrowserPreview: () -> Unit
) {
    val context = LocalContext.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Icon(
            imageVector = Icons.Default.Terminal,
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            tint = MaterialTheme.colorScheme.primary
        )
        
        Text(
            text = config.title ?: "${config.projectType.uppercase()} ${stringResource(R.string.workspace_project_suffix)}",
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        
        if (config.description != null) {
            Text(
                text = config.description,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        } else {
            Text(
                text = stringResource(R.string.workspace_click_buttons_below),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        
        Spacer(modifier = Modifier.height(16.dp))
        
        // 浏览器预览按钮（可选）
        if (config.preview.showPreviewButton && config.preview.url.isNotEmpty()) {
            Button(
                onClick = onOpenBrowserPreview,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                )
            ) {
                Icon(
                    imageVector = Icons.Default.Visibility,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = config.preview.previewButtonLabel,
                    style = MaterialTheme.typography.titleMedium
                )
            }
            
            Spacer(modifier = Modifier.height(8.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(8.dp))
        }
        
        // 显示命令按钮
        if (config.commands.isEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                )
            ) {
                Text(
                    text = stringResource(R.string.workspace_no_commands_configured),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(32.dp)
                )
            }
        } else {
            config.commands.forEach { command ->
                Button(
                    onClick = { onCommandExecute(command) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                ) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = command.label,
                        style = MaterialTheme.typography.titleMedium
                    )
                }
            }
        }
        
        Spacer(modifier = Modifier.height(16.dp))
        
        // 项目信息卡片
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
            )
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = stringResource(R.string.workspace_path_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = workspacePath,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}
