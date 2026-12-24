package com.xjw.qalbum.ui.gallery

import android.annotation.SuppressLint
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.animate
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Compress
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Unarchive
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.domain.model.GallerySort
import com.xjw.qalbum.ui.common.SelectedIdsSaver
import com.xjw.qalbum.ui.sources.SourceSortMenuButton
import com.xjw.qalbum.service.cleanup.CompressionCoordinator
import com.xjw.qalbum.ui.anim.aboveSharedImages
import com.xjw.qalbum.ui.anim.sharedContainer
import com.xjw.qalbum.ui.anim.untilScrolled
import com.xjw.qalbum.ui.cleanup.PurgeProgressDialog
import com.xjw.qalbum.ui.common.deleteResultText
import com.xjw.qalbum.ui.components.BackButton
import com.xjw.qalbum.ui.components.ConnectedChoiceRow
import com.xjw.qalbum.ui.components.DeleteImagesDialog
import com.xjw.qalbum.ui.components.EmptyState
import com.xjw.qalbum.ui.components.rememberFullSheetState
import com.xjw.qalbum.ui.components.FloatingActionToolbar
import com.xjw.qalbum.ui.components.LoadingState
import com.xjw.qalbum.ui.components.PhotoBadges
import com.xjw.qalbum.ui.components.PhotoGrid
import com.xjw.qalbum.ui.components.ReturnToTop
import com.xjw.qalbum.ui.components.ReturnToolbar
import com.xjw.qalbum.ui.components.SaveToAlbumSheet
import com.xjw.qalbum.ui.components.SectionHeader
import com.xjw.qalbum.ui.components.SelectionTopBar
import com.xjw.qalbum.ui.components.ToolbarIconAction
import com.xjw.qalbum.ui.components.ToolbarPrimaryAction
import com.xjw.qalbum.ui.components.TopBarCrossfade
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

// 网格自己留出顶栏的高度，不用 Scaffold 的内边距
@SuppressLint("UnusedMaterial3ScaffoldPaddingParameter")
@Composable
fun GalleryScreen(
    contentPadding: PaddingValues,
    onImageClick: (Long) -> Unit = {},
    onOpenArchive: () -> Unit = {},
    onOpenSources: () -> Unit = {},
    onSelectionModeChange: (Boolean) -> Unit = {},
    sharedScope: SharedTransitionScope? = null,
    animatedScope: AnimatedVisibilityScope? = null,
    imageShared: Boolean = false,
    /** 看图转场进行中 */
    imageTransition: Boolean = false,
    viewModel: GalleryViewModel = koinViewModel(),
) {
    val items = viewModel.timeline.collectAsLazyPagingItems()
    val gridState = rememberLazyGridState()
    val context = LocalContext.current
    val columns by viewModel.galleryColumns.collectAsState()
    val sort by viewModel.gallerySort.collectAsState()
    val largeThreshold by viewModel.largeThresholdBytes.collectAsState()
    val stackVariants by viewModel.stackVariants.collectAsState()
    val directory by viewModel.timelineDirectory.collectAsState()
    val located by viewModel.timelineLocator.located.collectAsState()
    val fastScroll by viewModel.fastScroll.collectAsState()
    val archiveVisible by viewModel.archiveVisible.collectAsState()
    val chatAvailable by viewModel.chatAvailable.collectAsState()
    ReturnToTop(gridState, key = "${sort.name}/$stackVariants", viewModel.timelineLocator::isActive)
    // 选中的图与弹窗开关一起保存，否则重建后会出现「删除 0 张」
    var selectedIds by rememberSaveable(stateSaver = SelectedIdsSaver) { mutableStateOf(setOf<Long>()) }
    var dialog by rememberSaveable { mutableStateOf<SelectionDialog?>(null) }
    var showPrefsSheet by rememberSaveable { mutableStateOf(false) }
    val compression = koinInject<CompressionCoordinator>()
    val selectionMode = selectedIds.isNotEmpty()
    val clearSelection = { selectedIds = emptySet() }
    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()
    // 用滚动条或换排序回到顶部时没有嵌套滚动，收起的顶栏要另外放下来，否则上面空着一块
    LaunchedEffect(gridState) {
        snapshotFlow { gridState.canScrollBackward }.collectLatest { scrolled ->
            if (!scrolled) animate(scrollBehavior.state.heightOffset, 0f) { value, _ -> scrollBehavior.state.heightOffset = value }
        }
    }
    // 网格从屏幕顶端排起，顶栏变化时不移动，拖动连选的位置才对得上
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + TopAppBarDefaults.TopAppBarExpandedHeight

    // 多选时隐藏底部导航栏
    val latestSelectionCallback by rememberUpdatedState(onSelectionModeChange)
    LaunchedEffect(selectionMode) { latestSelectionCallback(selectionMode) }
    DisposableEffect(Unit) { onDispose { latestSelectionCallback(false) } }
    BackHandler(enabled = selectionMode) { clearSelection() }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopBarCrossfade(selectionMode, Modifier.aboveSharedImages(if (imageShared) sharedScope else null, animatedScope, imageTransition)) { selecting ->
                if (selecting) {
                    SelectionTopBar(count = selectedIds.size, onClose = clearSelection)
                } else {
                    TopAppBar(
                        title = { Text("图库") },
                        actions = {
                            IconButton(
                                onClick = onOpenArchive,
                                shapes = IconButtonDefaults.shapes(),
                                modifier = Modifier.sharedContainer("archive-bar", sharedScope.untilScrolled(gridState, animatedScope), animatedScope),
                            ) { Icon(Icons.Outlined.Archive, contentDescription = "归档") }
                            if (chatAvailable) {
                                IconButton(onClick = onOpenSources, shapes = IconButtonDefaults.shapes()) {
                                    Icon(Icons.Outlined.Forum, contentDescription = "按聊天来源浏览")
                                }
                            }
                            IconButton(onClick = { showPrefsSheet = true }, shapes = IconButtonDefaults.shapes()) {
                                Icon(Icons.Outlined.Tune, contentDescription = "显示与排序")
                            }
                        },
                        scrollBehavior = scrollBehavior,
                    )
                }
            }
        },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { _ ->
        Box(modifier = Modifier.fillMaxSize()) {
            when {
                items.loadState.refresh is LoadState.Loading && items.itemCount == 0 ->
                    LoadingState(Modifier.padding(top = topInset, bottom = contentPadding.calculateBottomPadding()))
                items.itemCount == 0 -> EmptyState(
                    icon = Icons.Outlined.PhotoLibrary,
                    title = "暂无图片",
                    message = "请在「概览」中执行全量扫描",
                    modifier = Modifier.padding(top = topInset, bottom = contentPadding.calculateBottomPadding()),
                )
                else -> RefreshableGrid(items = items, topInset = topInset) {
                    PhotoGrid(
                        items = items,
                        columns = columns,
                        selectedIds = selectedIds,
                        gridState = gridState,
                        onOpen = { onImageClick(it.image.id) },
                        onSelectedIdsChange = { selectedIds = it },
                        onColumnsChange = viewModel::setColumns,
                        minColumns = SettingsRepository.MIN_GALLERY_COLUMNS,
                        maxColumns = SettingsRepository.MAX_GALLERY_COLUMNS,
                        badges = PhotoBadges(largeThresholdBytes = largeThreshold, stack = stackVariants),
                        sectionIds = viewModel::sectionIds,
                        directory = directory,
                        fastScroll = fastScroll,
                        contentPadding = PaddingValues(top = topInset, bottom = contentPadding.calculateBottomPadding()),
                        located = located,
                        sharedScope = if (imageShared) sharedScope else null,
                        animatedScope = animatedScope,
                    )
                }
            }

            ReturnToolbar(
                viewModel.timelineLocator,
                enabled = !selectionMode,
                // 在底部导航栏上方
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = contentPadding.calculateBottomPadding())
                    .consumeWindowInsets(WindowInsets.navigationBars),
            )
            FloatingActionToolbar(visible = selectionMode, modifier = Modifier.align(Alignment.BottomCenter)) {
                ToolbarIconAction(Icons.Outlined.Archive, "归档", onClick = {
                    val ids = selectedIds
                    viewModel.archiveImages(ids) { count ->
                        Toast.makeText(context, archivedText(count, archiveVisible), Toast.LENGTH_SHORT).show()
                        clearSelection()
                    }
                })
                ToolbarIconAction(Icons.Outlined.Compress, "压缩", onClick = {
                    compression.start(selectedIds)
                    clearSelection()
                })
                ToolbarIconAction(Icons.Outlined.Download, "保存到相册", onClick = { dialog = SelectionDialog.SAVE })
                ToolbarPrimaryAction(Icons.Outlined.Delete, "删除", onClick = { dialog = SelectionDialog.DELETE })
            }
        }
    }

    SelectionDialogs(
        open = dialog,
        ids = selectedIds,
        viewModel = viewModel,
        onClose = { dialog = null },
        onDone = clearSelection,
    )

    if (showPrefsSheet) {
        GalleryPreferenceSheet(
            columns = columns,
            sort = sort,
            thresholdBytes = largeThreshold,
            onColumns = viewModel::setColumns,
            onSort = viewModel::setSort,
            onThreshold = viewModel::setLargeThreshold,
            onDismiss = { showPrefsSheet = false },
        )
    }
}

/** 下拉刷新，只在用户主动下拉时显示指示器 */
@Composable
private fun RefreshableGrid(items: LazyPagingItems<*>, topInset: Dp = 0.dp, content: @Composable () -> Unit) {
    var refreshing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val state = rememberPullToRefreshState()
    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = {
            scope.launch {
                refreshing = true
                items.refresh()
                // 通常一瞬间就完成，指示器至少显示这么久
                delay(500)
                snapshotFlow { items.loadState.refresh }.first { it !is LoadState.Loading }
                refreshing = false
            }
        },
        state = state,
        modifier = Modifier.fillMaxSize(),
        indicator = {
            PullToRefreshDefaults.LoadingIndicator(
                state = state,
                isRefreshing = refreshing,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = topInset),
            )
        },
    ) { content() }
}

private enum class SelectionDialog { DELETE, SAVE }

/** 删除确认、保存面板与进度，图库与归档共用；[includeArchived] 为真时归档的图也处理 */
@Composable
private fun SelectionDialogs(
    open: SelectionDialog?,
    ids: Set<Long>,
    includeArchived: Boolean = false,
    viewModel: GalleryViewModel,
    onClose: () -> Unit,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    val subdirs by viewModel.exportSubdirs.collectAsState()
    val deleteProgress by viewModel.deleteProgress.collectAsState()
    fun finish(text: String) {
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        onDone()
    }
    if (ids.isNotEmpty()) when (open) {
        SelectionDialog.DELETE -> DeleteImagesDialog(
            imageIds = ids,
            includeArchived = includeArchived,
            onDismiss = onClose,
            onTrash = { options ->
                onClose()
                viewModel.moveImagesToTrash(ids, options) { finish(deleteResultText("已移入回收站", it, ids.size)) }
            },
            onPermanent = { options ->
                onClose()
                viewModel.deleteImagesPermanently(ids, options) { finish(deleteResultText("已永久删除", it, ids.size)) }
            },
        )
        SelectionDialog.SAVE -> SaveToAlbumSheet(
            imageCount = ids.size,
            subdirs = subdirs,
            onCreateSubdir = viewModel::createSubdir,
            onDismiss = onClose,
            onConfirm = { subdir, alsoTrash ->
                onClose()
                viewModel.saveImages(ids, subdir, alsoTrash, includeArchived, ::finish)
            },
        )
        null -> Unit
    }
    deleteProgress?.let { PurgeProgressDialog(it) }
}

/** 归档页。归档的图只能在这里删除 */
@Composable
fun ArchiveScreen(
    contentPadding: PaddingValues,
    onBack: () -> Unit,
    onImageClick: (Long) -> Unit = {},
    sharedScope: SharedTransitionScope? = null,
    animatedScope: AnimatedVisibilityScope? = null,
    imageShared: Boolean = false,
    imageTransition: Boolean = false,
    viewModel: GalleryViewModel = koinViewModel(),
) {
    val items = viewModel.archiveTimeline.collectAsLazyPagingItems()
    val directory by viewModel.archiveDirectory.collectAsState()
    val located by viewModel.archiveLocator.located.collectAsState()
    val fastScroll by viewModel.fastScroll.collectAsState()
    val largeThreshold by viewModel.largeThresholdBytes.collectAsState()
    val sort by viewModel.archiveSort.collectAsState()
    val gridState = rememberLazyGridState()
    val context = LocalContext.current
    var columns by rememberSaveable { mutableIntStateOf(4) }
    ReturnToTop(gridState, key = sort.name, viewModel.archiveLocator::isActive)
    var selectedIds by rememberSaveable(stateSaver = SelectedIdsSaver) { mutableStateOf(setOf<Long>()) }
    var dialog by rememberSaveable { mutableStateOf<SelectionDialog?>(null) }
    val compression = koinInject<CompressionCoordinator>()
    val selectionMode = selectedIds.isNotEmpty()
    val clearSelection = { selectedIds = emptySet() }

    BackHandler(enabled = selectionMode) { clearSelection() }

    // 顶栏高度固定，进入多选时网格不移动
    Scaffold(
        modifier = Modifier.sharedContainer("archive-bar", sharedScope, animatedScope),
        topBar = {
            TopBarCrossfade(selectionMode, Modifier.aboveSharedImages(if (imageShared) sharedScope else null, animatedScope, imageTransition)) { selecting ->
                if (selecting) {
                    SelectionTopBar(count = selectedIds.size, onClose = clearSelection)
                } else {
                    TopAppBar(
                        title = { Text("归档") },
                        navigationIcon = { BackButton(onBack) },
                        actions = { SourceSortMenuButton(sort = sort, onSort = viewModel::setArchiveSort) },
                    )
                }
            }
        },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { topPadding ->
        Box(modifier = Modifier.fillMaxSize().padding(top = topPadding.calculateTopPadding())) {
            when {
                items.loadState.refresh is LoadState.Loading && items.itemCount == 0 -> LoadingState()
                items.itemCount == 0 -> EmptyState(
                    icon = Icons.Outlined.Archive,
                    title = "暂无归档图片",
                    message = "归档的图片不会被清理，默认不在图库中显示。可在图库、看图页或聊天来源中归档。",
                )
                else -> PhotoGrid(
                    items = items,
                    columns = columns,
                    selectedIds = selectedIds,
                    gridState = gridState,
                    onOpen = { onImageClick(it.image.id) },
                    onSelectedIdsChange = { selectedIds = it },
                    onColumnsChange = { columns = it },
                    maxColumns = 6,
                    badges = PhotoBadges(archived = false, largeThresholdBytes = largeThreshold, size = !sort.byDate),
                    sectionIds = viewModel::archiveSectionIds,
                    directory = directory,
                    fastScroll = fastScroll,
                    contentPadding = contentPadding,
                    located = located,
                    sharedScope = if (imageShared) sharedScope else null,
                    animatedScope = animatedScope,
                )
            }

            ReturnToolbar(viewModel.archiveLocator, enabled = !selectionMode, modifier = Modifier.align(Alignment.BottomCenter))
            FloatingActionToolbar(visible = selectionMode, modifier = Modifier.align(Alignment.BottomCenter)) {
                ToolbarIconAction(Icons.Outlined.Unarchive, "取消归档", onClick = {
                    val ids = selectedIds
                    viewModel.unarchiveImages(ids) { count ->
                        Toast.makeText(context, "已取消归档 $count 张", Toast.LENGTH_SHORT).show()
                        clearSelection()
                    }
                })
                ToolbarIconAction(Icons.Outlined.Compress, "压缩", onClick = {
                    compression.start(selectedIds)
                    clearSelection()
                })
                ToolbarIconAction(Icons.Outlined.Download, "保存到相册", onClick = { dialog = SelectionDialog.SAVE })
                ToolbarPrimaryAction(Icons.Outlined.Delete, "删除", onClick = { dialog = SelectionDialog.DELETE })
            }
        }
    }

    SelectionDialogs(
        open = dialog,
        ids = selectedIds,
        includeArchived = true,
        viewModel = viewModel,
        onClose = { dialog = null },
        onDone = clearSelection,
    )
}

/** 不在图库显示时，提示去哪里找 */
internal fun archivedText(count: Int, visible: Boolean): String =
    if (visible) "已归档 $count 张，不会被清理" else "已归档 $count 张，可在「归档」中查看"

/** 图库的显示与排序 */
@Composable
private fun GalleryPreferenceSheet(
    columns: Int,
    sort: GallerySort,
    thresholdBytes: Long,
    onColumns: (Int) -> Unit,
    onSort: (GallerySort) -> Unit,
    onThreshold: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberFullSheetState()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 8.dp, end = 8.dp, bottom = 32.dp),
        ) {
            Text(
                "显示与排序",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            SectionHeader("每行图片数")
            val columnOptions = remember {
                (SettingsRepository.MIN_GALLERY_COLUMNS..SettingsRepository.MAX_GALLERY_COLUMNS).toList()
            }
            ConnectedChoiceRow(
                options = columnOptions,
                selected = columns,
                label = { "$it" },
                onSelect = onColumns,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            SectionHeader("排列顺序")
            ConnectedChoiceRow(
                options = GallerySort.entries.toList(),
                selected = sort,
                label = { it.label },
                onSelect = onSort,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            SectionHeader("大图标记阈值")
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                THRESHOLD_PRESETS.forEach { bytes ->
                    FilterChip(
                        selected = bytes == thresholdBytes,
                        onClick = { onThreshold(bytes) },
                        label = { Text(thresholdLabel(bytes)) },
                        leadingIcon = if (bytes == thresholdBytes) {
                            { Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                        } else {
                            null
                        },
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

private val THRESHOLD_PRESETS = listOf(
    512L * 1024,
    1L * 1024 * 1024,
    2L * 1024 * 1024,
    5L * 1024 * 1024,
    10L * 1024 * 1024,
)

private fun thresholdLabel(bytes: Long): String =
    if (bytes >= 1024 * 1024) "${bytes / (1024 * 1024)} MB" else "${bytes / 1024} KB"
