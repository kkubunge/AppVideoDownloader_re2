package com.aiutil.videodownloader.ui.browser

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aiutil.videodownloader.App
import com.aiutil.videodownloader.BuildConfig
import com.aiutil.videodownloader.browser.TabManager
import com.aiutil.videodownloader.core.DebugLog
import com.aiutil.videodownloader.model.DetectedVideo
import com.aiutil.videodownloader.model.DownloadStatus
import com.aiutil.videodownloader.util.Clip
import kotlinx.coroutines.flow.MutableStateFlow

@Composable
fun BrowserScreen(
    viewModel: BrowserViewModel,
    tabManager: TabManager,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val activeTab = tabManager.activeTab

    // 탭이 바뀌면 감지 목록도 그 탭의 것으로 갈아탄다.
    val detectionFlow = remember(activeTab?.id) {
        activeTab?.detections?.videos ?: MutableStateFlow(emptyList<DetectedVideo>())
    }
    val detected by detectionFlow.collectAsStateWithLifecycle()

    val onScreenFlow = remember(activeTab?.id) {
        activeTab?.detections?.onScreenVideos ?: MutableStateFlow(emptyList<DetectedVideo>())
    }
    val onScreen by onScreenFlow.collectAsStateWithLifecycle()

    val bookmarks by App.bookmarks.items.collectAsStateWithLifecycle()
    val history by App.history.items.collectAsStateWithLifecycle()
    val debugLines by DebugLog.lines.collectAsStateWithLifecycle()

    // 받기를 눌러 보기 전에 '받음' 표시를 하기 위한 주소 모음.
    // 페이지 주소까지 대조하면 같은 페이지의 모든 영상이 받은 것으로 표시되므로
    // 영상 주소만 쓴다.
    val downloadedUrls = remember(history) {
        history.asSequence()
            .filter { it.status == DownloadStatus.COMPLETED }
            .map { normalizeUrl(it.url) }
            .toSet()
    }

    LaunchedEffect(activeTab?.id, activeTab?.url) {
        viewModel.syncAddress(activeTab?.url.orEmpty())
    }

    // 되살린 탭은 실제로 볼 때 비로소 불러온다.
    LaunchedEffect(activeTab?.id) {
        activeTab?.loadPendingIfNeeded()
    }

    LaunchedEffect(viewModel.pendingLoad, activeTab?.id) {
        val target = viewModel.pendingLoad ?: return@LaunchedEffect
        val tab = tabManager.activeTab ?: return@LaunchedEffect
        focusManager.clearFocus()
        tab.loadUrl(target)
        viewModel.consumePendingLoad()
    }

    BackHandler(enabled = activeTab?.canGoBack == true) {
        activeTab?.goBack()
    }

    Column(modifier) {
        // bookmarks를 remember 키로 쓰면 즐겨찾기가 바뀔 때 메뉴 문구도 따라 바뀐다.
        val isBookmarked = remember(bookmarks, activeTab?.url) {
            activeTab?.url?.let { App.bookmarks.contains(it) } == true
        }

        AddressBar(
            viewModel = viewModel,
            tabManager = tabManager,
            isBookmarked = isBookmarked,
            detectedCount = detected.size,
        )

        // 페이지 내용과 주소창 사이의 경계. 사이트 배경이 밝으면 이 선이 없을 때
        // 주소창이 어디까지인지 알 수 없다.
        HorizontalDivider(thickness = 0.5.dp)

        // 진행률을 알 수 있으면 그대로 보여주고, 아직 모를 때만 불확정 막대를 쓴다.
        activeTab?.takeIf { it.isLoading }?.let { tab ->
            if (tab.progress in 1..99) {
                LinearProgressIndicator(
                    progress = { tab.progress / 100f },
                    modifier = Modifier.fillMaxWidth().height(2.dp),
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(2.dp))
            }
        }

        val showStartPage = activeTab == null || activeTab.url.isBlank()
        val scrollTopThresholdPx = with(LocalDensity.current) { 180.dp.roundToPx() }
        val showScrollToTop = !showStartPage && (activeTab?.scrollY ?: 0) > scrollTopThresholdPx

        // 받기 버튼은 하단 막대로 옮겼다. 페이지 위에 떠 있으면 내용을 가린다.
        Box(Modifier.weight(1f)) {
            if (showStartPage) {
                // 아직 아무것도 열지 않았으면 WebView를 붙이지 않는다. 내용이 없는
                // WebView가 검은 사각형으로 그려지면서 주소창 영역까지 덮는 기기가 있다.
                StartPage(onOpen = viewModel::open, modifier = Modifier.fillMaxSize())
            } else {
                activeTab?.let { tab ->
                    val currentWebView = tab.webView
                    AndroidView(
                        factory = { ctx ->
                            FrameLayout(ctx).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                )
                            }
                        },
                        update = { container ->
                            if (container.childCount != 1 || container.getChildAt(0) !== currentWebView) {
                                container.removeAllViews()
                                (currentWebView.parent as? ViewGroup)?.removeView(currentWebView)
                                container.addView(
                                    currentWebView,
                                    FrameLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                    ),
                                )
                            }
                            currentWebView.visibility = View.VISIBLE
                            currentWebView.onResume()
                            currentWebView.requestLayout()
                            currentWebView.invalidate()
                        },
                        onRelease = { container ->
                            container.removeAllViews()
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }

            androidx.compose.animation.AnimatedVisibility(
                visible = showScrollToTop,
                enter = fadeIn() + scaleIn(),
                exit = fadeOut() + scaleOut(),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 16.dp, bottom = 16.dp),
            ) {
                val dark = isSystemInDarkTheme()
                SmallFloatingActionButton(
                    onClick = { activeTab?.scrollToTop() },
                    shape = CircleShape,
                    containerColor = if (dark) {
                        Color(0xE6303134)
                    } else {
                        Color(0xF0FFFFFF)
                    },
                    contentColor = if (dark) Color(0xFFE8EAED) else Color(0xFF202124),
                ) {
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowUp,
                        contentDescription = "맨 위로",
                    )
                }
            }

            if (viewModel.resolving) {
                Surface(
                    color = Color.Black.copy(alpha = 0.35f),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
            }
        }
    }

    when (viewModel.sheet) {
        BrowserViewModel.Sheet.DETECTED -> DetectedVideoSheet(
            onScreenVideos = onScreen,
            allVideos = detected,
            downloadedUrls = downloadedUrls,
            onDownload = {
                viewModel.sheet = null
                viewModel.onDownloadRequested(it, onScreen + detected)
            },
            onRescan = {
                activeTab?.rescanVideos()
                viewModel.notify("목록을 비우고 현재 페이지를 다시 스캔합니다")
            },
            onDiagnose = {
                viewModel.runSiteDiagnostics(activeTab)
            },
            onDismiss = { viewModel.sheet = null },
        )

        BrowserViewModel.Sheet.TABS -> TabsSheet(
            tabs = tabManager.tabs,
            activeTabId = tabManager.activeTabId,
            onSelect = {
                tabManager.select(it.id)
                viewModel.sheet = null
            },
            onClose = { tabManager.closeTab(context, it.id) },
            onNewTab = {
                if (tabManager.openTab(context) == null) {
                    viewModel.notify("탭은 최대 ${TabManager.MAX_TABS}개까지 열 수 있습니다")
                }
                viewModel.sheet = null
            },
            onDismiss = { viewModel.sheet = null },
        )

        BrowserViewModel.Sheet.BOOKMARKS -> BookmarksSheet(
            bookmarks = bookmarks,
            onOpen = {
                viewModel.open(it.url)
                viewModel.sheet = null
            },
            onDelete = { App.bookmarks.remove(it.id) },
            onDismiss = { viewModel.sheet = null },
        )

        BrowserViewModel.Sheet.DEBUG -> DebugLogSheet(
            lines = debugLines,
            diagnosing = viewModel.diagnosing,
            onDiagnose = { viewModel.runSiteDiagnostics(activeTab) },
            onCopy = {
                Clip.copy(context, DebugLog.dump(), label = "동작 기록")
                viewModel.notify("진단 및 동작 기록을 복사했습니다")
            },
            onCopyChunk = { index ->
                val chunks = DebugLog.dumpChunks(3000)
                val i = index.coerceIn(0, chunks.lastIndex)
                Clip.copy(context, "(${i + 1}/${chunks.size})\n" + chunks[i], label = "동작 기록")
                viewModel.notify("기록 ${i + 1}/${chunks.size} 조각을 복사했습니다")
                chunks.size
            },
            onClear = { DebugLog.clear() },
            onDismiss = { viewModel.sheet = null },
        )

        BrowserViewModel.Sheet.HISTORY -> DownloadHistorySheet(
            entries = history,
            onClear = {
                App.history.clear()
                viewModel.sheet = null
            },
            onDismiss = { viewModel.sheet = null },
        )

        null -> Unit
    }

    viewModel.unsupportedSiteMessage?.let { message ->
        AlertDialog(
            onDismissRequest = viewModel::dismissUnsupportedSiteDialog,
            title = { Text("다운로드할 수 없는 사이트") },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = viewModel::dismissUnsupportedSiteDialog) {
                    Text("확인")
                }
            },
        )
    }

    viewModel.historyPrompt?.let { prompt ->
        DownloadHistoryDialog(
            entries = prompt.entries,
            onRescan = {
                viewModel.dismissHistoryPrompt()
                activeTab?.rescanVideos()
                viewModel.sheet = BrowserViewModel.Sheet.DETECTED
                viewModel.notify("목록을 비우고 현재 페이지를 다시 스캔합니다")
            },
            onConfirm = viewModel::confirmHistoryDownload,
            onDismiss = viewModel::dismissHistoryPrompt,
        )
    }

    viewModel.downloadPlan?.let { plan ->
        DownloadConfirmSheet(
            plan = plan,
            selectedIndex = viewModel.selectedVariantIndex,
            onSelectVariant = viewModel::selectVariant,
            onShowList = {
                viewModel.dismissPlan()
                viewModel.sheet = BrowserViewModel.Sheet.DETECTED
            },
            onRescan = {
                viewModel.dismissPlan()
                activeTab?.rescanVideos()
                viewModel.sheet = BrowserViewModel.Sheet.DETECTED
                viewModel.notify("목록을 비우고 현재 페이지를 다시 스캔합니다")
            },
            onConfirm = viewModel::confirmDownload,
            onDismiss = viewModel::dismissPlan,
        )
    }
}

@Composable
private fun AddressBar(
    viewModel: BrowserViewModel,
    tabManager: TabManager,
    isBookmarked: Boolean,
    detectedCount: Int,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val activeTab = tabManager.activeTab
    val currentUrl = activeTab?.url.orEmpty()
    var menuOpen by remember { mutableStateOf(false) }
    var isEditing by remember { mutableStateOf(false) }
    var fieldValue by remember { mutableStateOf(TextFieldValue("")) }
    val focusRequester = remember { FocusRequester() }
    val wifiOnly by App.settings.wifiOnly.collectAsStateWithLifecycle()

    // 탭 전환·페이지 이동 시 편집 중이 아니면 주소를 최신 상태로 맞춘다.
    LaunchedEffect(activeTab?.id, currentUrl) {
        if (!isEditing) {
            fieldValue = TextFieldValue(currentUrl)
        }
    }

    // 주소창을 눌러 편집 모드에 들어가면 즉시 포커스를 주고 전체 주소를 선택한다.
    LaunchedEffect(isEditing) {
        if (isEditing) {
            focusRequester.requestFocus()
        }
    }

    BackHandler(enabled = isEditing) {
        isEditing = false
        viewModel.onAddressFocusChanged(false, currentUrl)
        focusManager.clearFocus()
    }

    // 크롬 안드로이드 툴바 색상(다크/라이트 직접 지정으로 동적 테마 대비 저하 방지).
    val dark = isSystemInDarkTheme()
    val barColor = if (dark) Color(0xFF1F1F1F) else Color(0xFFFFFFFF)
    val pillColor = if (dark) Color(0xFF35363A) else Color(0xFFEFF1F3)
    val barContentColor = if (dark) Color(0xFFE8EAED) else Color(0xFF202124)
    val subtleContentColor = if (dark) Color(0xFF9AA0A6) else Color(0xFF5F6368)
    val pillShape = RoundedCornerShape(24.dp)

    fun startEditing() {
        val initial = currentUrl.ifBlank { viewModel.addressText }
        fieldValue = TextFieldValue(text = initial, selection = TextRange(0, initial.length))
        viewModel.addressText = initial
        viewModel.onAddressFocusChanged(true, currentUrl)
        isEditing = true
    }

    fun finishEditing(submit: Boolean) {
        val text = fieldValue.text
        isEditing = false
        viewModel.onAddressFocusChanged(false, currentUrl)
        focusManager.clearFocus()
        if (submit && text.isNotBlank()) {
            viewModel.addressText = text
            viewModel.submitAddress(text)
        }
    }

    Surface(color = barColor, contentColor = barContentColor) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!isEditing) {
                IconButton(
                    onClick = {
                        activeTab?.goHome()
                        viewModel.addressText = ""
                    },
                    modifier = Modifier.size(42.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Home,
                        contentDescription = "시작 화면",
                        modifier = Modifier.size(24.dp),
                        tint = barContentColor,
                    )
                }

                Spacer(Modifier.width(2.dp))

                // 크롬 스타일 둥근 알약 주소창 (평소에는 도메인만 깔끔하게 표시)
                val displayHost = remember(currentUrl) { chromeDisplayHost(currentUrl) }
                Surface(
                    color = pillColor,
                    shape = pillShape,
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp)
                        .clip(pillShape)
                        .clickable { startEditing() },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = if (currentUrl.isNotBlank()) {
                                Icons.Outlined.Tune
                            } else {
                                Icons.Default.Search
                            },
                            contentDescription = null,
                            modifier = Modifier.size(19.dp),
                            tint = if (currentUrl.isNotBlank()) barContentColor else subtleContentColor,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = displayHost.ifBlank { "검색어 또는 URL 입력" },
                            color = if (displayHost.isNotBlank()) barContentColor else subtleContentColor,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                Spacer(Modifier.width(4.dp))

                IconButton(
                    onClick = {
                        if (tabManager.openTab(context) == null) {
                            viewModel.notify("탭은 최대 ${TabManager.MAX_TABS}개까지 열 수 있습니다")
                        }
                    },
                    modifier = Modifier.size(42.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = "새 탭",
                        modifier = Modifier.size(24.dp),
                        tint = barContentColor,
                    )
                }

                TabCountButton(
                    count = tabManager.count,
                    onClick = { viewModel.sheet = BrowserViewModel.Sheet.TABS },
                )

                Box {
                    IconButton(
                        onClick = { menuOpen = true },
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = "메뉴",
                            modifier = Modifier.size(22.dp),
                            tint = barContentColor,
                        )
                    }

                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        // 크롬 3점 메뉴 상단 빠른 동작 막대 (뒤로 · 앞으로 · 즐겨찾기 · 새로고침)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(
                                onClick = {
                                    menuOpen = false
                                    activeTab?.goBack()
                                },
                                enabled = activeTab?.canGoBack == true,
                            ) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "뒤로")
                            }
                            IconButton(
                                onClick = {
                                    menuOpen = false
                                    activeTab?.goForward()
                                },
                                enabled = activeTab?.canGoForward == true,
                            ) {
                                Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "앞으로")
                            }
                            IconButton(
                                onClick = {
                                    menuOpen = false
                                    viewModel.toggleBookmark(
                                        url = currentUrl,
                                        title = activeTab?.displayTitle.orEmpty(),
                                    )
                                },
                                enabled = currentUrl.isNotBlank(),
                            ) {
                                Icon(
                                    imageVector = if (isBookmarked) Icons.Default.Star else Icons.Outlined.StarBorder,
                                    contentDescription = if (isBookmarked) "즐겨찾기에서 제거" else "즐겨찾기 추가",
                                )
                            }
                            IconButton(
                                onClick = {
                                    menuOpen = false
                                    if (activeTab?.isLoading == true) activeTab.stopLoading()
                                    else activeTab?.reload()
                                },
                                enabled = currentUrl.isNotBlank(),
                            ) {
                                Icon(
                                    imageVector = if (activeTab?.isLoading == true) Icons.Default.Close else Icons.Default.Refresh,
                                    contentDescription = if (activeTab?.isLoading == true) "중지" else "새로고침",
                                )
                            }
                        }

                        HorizontalDivider()

                        DropdownMenuItem(
                            text = { Text("새 탭") },
                            onClick = {
                                menuOpen = false
                                if (tabManager.openTab(context) == null) {
                                    viewModel.notify("탭은 최대 ${TabManager.MAX_TABS}개까지 열 수 있습니다")
                                }
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("탭 목록 (${tabManager.count})") },
                            onClick = {
                                menuOpen = false
                                viewModel.sheet = BrowserViewModel.Sheet.TABS
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("즐겨찾기 목록") },
                            onClick = {
                                menuOpen = false
                                viewModel.sheet = BrowserViewModel.Sheet.BOOKMARKS
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("찾은 영상 목록 (${detectedCount})") },
                            onClick = {
                                menuOpen = false
                                viewModel.sheet = BrowserViewModel.Sheet.DETECTED
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("영상 다시 스캔") },
                            enabled = currentUrl.isNotBlank(),
                            onClick = {
                                menuOpen = false
                                activeTab?.rescanVideos()
                                viewModel.notify("목록을 비우고 현재 페이지를 다시 스캔합니다")
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("다운로드 이력") },
                            onClick = {
                                menuOpen = false
                                viewModel.sheet = BrowserViewModel.Sheet.HISTORY
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Wi-Fi에서만 받기: ${if (wifiOnly) "켜짐" else "꺼짐"}") },
                            onClick = {
                                menuOpen = false
                                val next = !wifiOnly
                                App.settings.setWifiOnly(next)
                                viewModel.notify(
                                    if (next) "Wi-Fi에서만 받기를 켰습니다" else "Wi-Fi에서만 받기를 껐습니다"
                                )
                            },
                        )

                        HorizontalDivider()

                        DropdownMenuItem(
                            text = { Text("현재 사이트 진단") },
                            enabled = currentUrl.isNotBlank(),
                            onClick = {
                                menuOpen = false
                                viewModel.runSiteDiagnostics(activeTab)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("사이트 진단 · 동작 기록") },
                            onClick = {
                                menuOpen = false
                                viewModel.sheet = BrowserViewModel.Sheet.DEBUG
                            },
                        )

                        // 설치된 것이 어느 빌드인지 바로 확인하기 위한 표시.
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = "빌드 ${BuildConfig.BUILD_ID}",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            },
                            enabled = false,
                            onClick = {},
                        )
                    }
                }
            } else {
                // 편집 모드: 크롬처럼 툴바 전체 너비를 주소 입력에 사용해 긴 URL도 편하게 수정한다.
                var hadFocus by remember { mutableStateOf(false) }

                Surface(
                    color = pillColor,
                    shape = pillShape,
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp)
                        .padding(horizontal = 6.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(start = 12.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            modifier = Modifier.size(19.dp),
                            tint = subtleContentColor,
                        )
                        Spacer(Modifier.width(8.dp))
                        Box(
                            modifier = Modifier.weight(1f),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (fieldValue.text.isEmpty()) {
                                Text(
                                    text = "검색어 또는 URL 입력",
                                    color = subtleContentColor,
                                    fontSize = 15.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            BasicTextField(
                                value = fieldValue,
                                onValueChange = { next ->
                                    fieldValue = next
                                    viewModel.addressText = next.text
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(focusRequester)
                                    .onFocusChanged { state ->
                                        if (state.isFocused) {
                                            hadFocus = true
                                        } else if (hadFocus) {
                                            finishEditing(submit = false)
                                        }
                                    },
                                singleLine = true,
                                textStyle = TextStyle(
                                    color = barContentColor,
                                    fontSize = 15.sp,
                                ),
                                cursorBrush = SolidColor(barContentColor),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                keyboardActions = KeyboardActions(onGo = { finishEditing(submit = true) }),
                            )
                        }
                        if (fieldValue.text.isNotEmpty()) {
                            IconButton(
                                onClick = {
                                    fieldValue = TextFieldValue("")
                                    viewModel.addressText = ""
                                },
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "지우기",
                                    modifier = Modifier.size(18.dp),
                                    tint = subtleContentColor,
                                )
                            }
                            IconButton(
                                onClick = { finishEditing(submit = true) },
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                    contentDescription = "이동",
                                    modifier = Modifier.size(18.dp),
                                    tint = barContentColor,
                                )
                            }
                        } else {
                            IconButton(
                                onClick = { finishEditing(submit = false) },
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "닫기",
                                    modifier = Modifier.size(18.dp),
                                    tint = subtleContentColor,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 크롬 주소창처럼 비편집 상태에서 `https://www.`를 떼고 호스트명만 깔끔하게 표시한다. */
internal fun chromeDisplayHost(url: String): String {
    val trimmed = url.trim()
    if (trimmed.isBlank()) return ""
    val host = runCatching { java.net.URL(trimmed).host }.getOrNull().orEmpty()
    return if (host.isNotBlank()) host.removePrefix("www.") else trimmed
}

/** 크롬처럼 열린 탭 수를 둥근 네모 안에 보여주는 버튼. */
@Composable
private fun TabCountButton(count: Int, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(42.dp),
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .border(1.8.dp, LocalContentColor.current, RoundedCornerShape(6.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (count > 99) ":D" else count.toString(),
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = LocalContentColor.current,
            )
        }
    }
}

/** 주소를 입력하기 전에 보여주는 시작 화면. 자주 쓰는 사이트를 바로 열 수 있다. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StartPage(onOpen: (String) -> Unit, modifier: Modifier = Modifier) {
    val shortcuts = remember {
        listOf(
            "네이버" to "https://m.naver.com",
            "구글" to "https://www.google.com",
            "다음" to "https://m.daum.net",
            "X (트위터)" to "https://x.com",
            "인스타그램" to "https://www.instagram.com",
            "페이스북" to "https://m.facebook.com",
            "비메오" to "https://vimeo.com",
            "데일리모션" to "https://www.dailymotion.com",
        )
    }

    Surface(modifier = modifier, color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(20.dp)) {
            Text(
                text = "영상이 있는 페이지를 열면\n받을 수 있는 영상을 자동으로 찾아 드립니다.",
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Start,
            )
            Text(
                text = "DRM으로 보호된 영상과 YouTube는 지원하지 않습니다.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )

            // 어느 빌드를 쓰고 있는지 화면만 봐도 알 수 있게 한다.
            Text(
                text = "빌드 ${BuildConfig.BUILD_ID}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, bottom = 20.dp),
            )

            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 110.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                items(shortcuts) { (label, url) ->
                    ElevatedCard(onClick = { onOpen(url) }) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(72.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}
