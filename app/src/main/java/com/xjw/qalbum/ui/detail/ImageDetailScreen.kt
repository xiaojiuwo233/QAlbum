package com.xjw.qalbum.ui.detail

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Compress
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Unarchive
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.ui.anim.aboveSharedImages
import com.xjw.qalbum.ui.anim.sharedImage
import com.xjw.qalbum.ui.common.formatBytes
import com.xjw.qalbum.ui.common.sourceLabel
import com.xjw.qalbum.ui.components.DeleteImagesDialog
import com.xjw.qalbum.ui.components.LocatingIndicator
import com.xjw.qalbum.service.cleanup.PictureDeleteOptions
import com.xjw.qalbum.ui.components.PreviewAction
import com.xjw.qalbum.ui.components.SaveToAlbumSheet
import com.xjw.qalbum.ui.components.VariantStrip
import com.xjw.qalbum.ui.components.ViewerActionBar
import com.xjw.qalbum.ui.components.ViewerIconButton
import com.xjw.qalbum.ui.components.ViewerState
import com.xjw.qalbum.ui.components.ViewerTopBar
import com.xjw.qalbum.ui.components.viewerGestures
import com.xjw.qalbum.ui.components.viewerLayer
import com.xjw.qalbum.ui.components.ZoomableImage
import com.xjw.qalbum.ui.imageloading.ImageEntityModel
import com.xjw.qalbum.ui.imageloading.TileImageKeys
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel

@Composable
fun ImageDetailScreen(
    imageId: Long,
    onBack: () -> Unit,
    archiveOnly: Boolean = false,
    /** 把下面的网格换成按时间排列并定位到这张图，加载好后返回；本来就按时间排列时为 null */
    locate: (suspend (Long) -> Unit)? = null,
    sharedScope: SharedTransitionScope? = null,
    animatedScope: AnimatedVisibilityScope? = null,
    /** 看图转场进行中 */
    imageTransition: Boolean = false,
    viewModel: ImageDetailViewModel = koinViewModel(),
) {
    // 同步加载，第一帧就画出图片，共享元素才有终点
    viewModel.load(imageId, archiveOnly)
    val state by viewModel.state.collectAsState()
    val toast by viewModel.toast.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showSaveSheet by remember { mutableStateOf(false) }
    val exportSubdirs by viewModel.exportSubdirs.collectAsState()

    LaunchedEffect(toast) {
        toast?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.consumeToast()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        when (val s = state) {
            ImageDetailState.Loading -> CenteredLoading()
            ImageDetailState.NotFound -> CenteredText("图片不存在或已被清理")
            is ImageDetailState.Ready -> ImmersivePhotoViewer(
                state = s,
                entityFor = viewModel::entityFor,
                onBack = onBack,
                onPageSelected = viewModel::select,
                onToggleArchive = { viewModel.toggleArchive(onExhausted = onBack) },
                onExport = { showSaveSheet = true },
                onCompress = viewModel::compress,
                onSelectVariant = viewModel::selectVariant,
                onOpenExternal = {
                    viewModel.prepareOpenExternal { target ->
                        val intent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(target.uri, target.mimeType)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        runCatching {
                            context.startActivity(Intent.createChooser(intent, "打开图片"))
                        }.onFailure {
                            Toast.makeText(context, "未找到可打开图片的应用", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                onMoveToTrash = { options -> viewModel.moveCurrentToTrash(options, onExhausted = onBack) },
                onDeletePermanently = { options -> viewModel.deleteCurrentPermanently(options, onExhausted = onBack) },
                // 准备好再返回，图片直接飞到新的位置
                onLocate = locate?.let { prepare -> { id -> scope.launch { prepare(id); onBack() } } },
                archiveOnly = archiveOnly,
                sharedScope = sharedScope,
                animatedScope = animatedScope,
                imageTransition = imageTransition,
            )
        }
    }

    if (showSaveSheet) {
        SaveToAlbumSheet(
            imageCount = 1,
            subdirs = exportSubdirs,
            onCreateSubdir = viewModel::createSubdir,
            onDismiss = { showSaveSheet = false },
            onConfirm = { subdir, alsoTrash ->
                showSaveSheet = false
                viewModel.saveCurrent(subdir, alsoTrash, onExhausted = onBack)
            },
            allowTrash = archiveOnly || (state as? ImageDetailState.Ready)?.current?.isArchived != true,
        )
    }
}

@Composable
private fun ImmersivePhotoViewer(
    state: ImageDetailState.Ready,
    entityFor: suspend (Long) -> ImageEntity?,
    onBack: () -> Unit,
    /** 翻到了这张图 */
    onPageSelected: (Long) -> Unit,
    onSelectVariant: (Long) -> Unit,
    onToggleArchive: () -> Unit,
    onExport: () -> Unit,
    onCompress: () -> Unit,
    onOpenExternal: () -> Unit,
    onMoveToTrash: (PictureDeleteOptions) -> Unit,
    onDeletePermanently: (PictureDeleteOptions) -> Unit,
    onLocate: ((Long) -> Unit)?,
    /** 从归档页打开，归档的图也可删除 */
    archiveOnly: Boolean = false,
    sharedScope: SharedTransitionScope? = null,
    animatedScope: AnimatedVisibilityScope? = null,
    imageTransition: Boolean = false,
) {
    val viewer = remember { ViewerState() }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    val latestOnBack by rememberUpdatedState(onBack)
    val chromeFade = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val chromeSlideIn = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
    val chromeSlideOut = MaterialTheme.motionScheme.fastSpatialSpec<IntOffset>()
    val latestOnPageSelected by rememberUpdatedState(onPageSelected)
    // 页数、key 与图片都从这里读，换清单时与页码一起改（见 FollowIds）
    val pagerIds = remember { mutableStateOf(state.ids) }
    val pagerState = rememberPagerState(
        initialPage = state.currentIndex,
        pageCount = { pagerIds.value.size },
    )
    FollowIds(pagerState, pagerIds, state.ids, state.currentIndex)

    LaunchedEffect(pagerState) {
        snapshotFlow { pagerIds.value.getOrNull(pagerState.settledPage) }
            .filterNotNull()
            .distinctUntilChanged()
            .collect { id -> latestOnPageSelected(id) }
    }
    /** 刚翻页时当前图还是上一张，先切到屏幕上的这张再操作 */
    fun onShown(action: () -> Unit): () -> Unit = {
        pagerIds.value.getOrNull(pagerState.currentPage)?.let(latestOnPageSelected)
        action()
    }
    BackHandler(enabled = viewer.handlesBack, onBack = viewer::back)

    Box(Modifier.fillMaxSize().viewerGestures(viewer) { latestOnBack() }) {
        Box(Modifier.fillMaxSize().viewerLayer(viewer)) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                key = { index -> pagerIds.value[index] },
            ) { page ->
                val id = pagerIds.value[page]
                FullscreenPhoto(
                    id = id,
                    // 当前页可能显示的是其他版本
                    fallback = if (id == state.pageId) state.current else null,
                    entityFor = entityFor,
                    isActive = page == pagerState.currentPage,
                    // 按 id 判断当前图：清单换过后页码会变
                    shared = id == state.pageId,
                    resetSignal = viewer.zoomReset,
                    onTap = viewer::toggleChrome,
                    onZoomChanged = { if (page == pagerState.currentPage) viewer.zoom = it },
                    sharedScope = sharedScope,
                    animatedScope = animatedScope,
                )
            }

            AnimatedVisibility(
                visible = viewer.chromeShown,
                enter = fadeIn(chromeFade),
                exit = fadeOut(chromeFade),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .aboveSharedImages(sharedScope, animatedScope, imageTransition),
            ) {
                val image = state.current
                ViewerTopBar(
                    time = image.mtime,
                    info = "${state.currentIndex + 1} / ${state.ids.size} · ${sourceLabel(image.sourceType)} · ${formatBytes(image.size)}",
                    onBack = onBack,
                    backIcon = Icons.AutoMirrored.Outlined.ArrowBack,
                    backLabel = "返回",
                ) {
                    ViewerIconButton(Icons.AutoMirrored.Outlined.OpenInNew, "用其他应用打开", onShown(onOpenExternal))
                    Spacer(Modifier.width(4.dp))
                }
            }

            AnimatedVisibility(
                visible = viewer.chromeShown && !viewer.detailsVisible,
                enter = slideInVertically(chromeSlideIn) { it / 2 } + fadeIn(chromeFade),
                exit = slideOutVertically(chromeSlideOut) { it / 2 } + fadeOut(chromeFade),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .aboveSharedImages(sharedScope, animatedScope, imageTransition),
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (state.variants.size >= 2) {
                        VariantStrip(
                            variants = state.variants,
                            currentId = state.current.id,
                            onSelect = onSelectVariant,
                        )
                    }
                    BottomActions(
                        image = state.current,
                        onToggleArchive = onShown(onToggleArchive),
                        onCompress = onShown(onCompress),
                        onInfo = onShown(viewer::showDetails),
                        onExport = onShown(onExport),
                        onDelete = onShown { confirmDelete = true },
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = viewer.detailsVisible,
            enter = slideInVertically(chromeSlideIn) { it } + fadeIn(chromeFade),
            exit = slideOutVertically(chromeSlideOut) { it } + fadeOut(chromeFade),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .aboveSharedImages(sharedScope, animatedScope, imageTransition),
        ) {
            PhotoDetailsSheet(
                image = state.current,
                onClose = { viewer.detailsVisible = false },
                onLocate = onLocate?.let { locate -> { viewer.locate(); locate(state.pageId) } },
            )
        }
        LocatingIndicator(viewer)

        if (confirmDelete) {
            DeleteImagesDialog(
                imageIds = listOf(state.current.id),
                includeArchived = archiveOnly,
                onDismiss = { confirmDelete = false },
                onTrash = { options ->
                    confirmDelete = false
                    onMoveToTrash(options)
                },
                onPermanent = { options ->
                    confirmDelete = false
                    onDeletePermanently(options)
                },
            )
        }
    }
}

/**
 * 把 [ids] 交给 pager，同时把页码移到当前图的新位置，当前图不在时到 [fallbackPage]。
 * 必须一起改：pager 只在附近一百来项里按 key 找，找不到会先换成别的图，当前图重建后共享元素会再飞一次
 */
@Composable
internal fun FollowIds(pagerState: PagerState, pagerIds: MutableState<List<Long>>, ids: List<Long>, fallbackPage: Int) {
    SideEffect {
        val before = pagerIds.value
        if (before === ids) return@SideEffect
        val page = before.getOrNull(pagerState.currentPage)?.let(ids::indexOf)?.takeIf { it >= 0 } ?: fallbackPage
        if (page != pagerState.currentPage) pagerState.requestScrollToPage(page, pagerState.currentPageOffsetFraction)
        pagerIds.value = ids
    }
}

@Composable
private fun FullscreenPhoto(
    id: Long,
    fallback: ImageEntity?,
    entityFor: suspend (Long) -> ImageEntity?,
    isActive: Boolean,
    shared: Boolean,
    resetSignal: Int,
    onTap: () -> Unit,
    onZoomChanged: (Float) -> Unit,
    sharedScope: SharedTransitionScope? = null,
    animatedScope: AnimatedVisibilityScope? = null,
) {
    // 当前页立即显示已加载的图，相邻页按 id 加载
    val loaded by produceState<ImageEntity?>(initialValue = fallback, key1 = id) {
        if (value == null) value = entityFor(id)
    }
    // 是否在转场，看 NavHost 那一层（见 AppNavigation.page）
    val pageTransition = animatedScope?.transition
    val navTransition = pageTransition?.let { it.parentTransition ?: it }
    val settled = navTransition == null || navTransition.currentState == navTransition.targetState
    val leaving = pageTransition?.targetState == EnterExitState.PostExit
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val entity = fallback ?: loaded
        if (entity == null) {
            LoadingIndicator(color = Color.White)
            return@Box
        }
        ZoomableImage(
            model = ImageEntityModel(entity),
            contentDescription = entity.filename,
            // 切换版本时复位缩放
            stateKey = entity.id,
            isActive = isActive,
            resetSignal = resetSignal,
            onTap = onTap,
            onZoomChanged = onZoomChanged,
            aspectRatio = entity.aspectRatioOrNull(),
            // 只有当前图参与共享元素，否则翻过的页会一起飞回
            imageModifier = Modifier.sharedImage("image-$id", if (shared) sharedScope else null, animatedScope),
            // 网格里的小图先顶上
            placeholderKey = TileImageKeys[id],
            // 按时间定位后，格子也先用这张大图
            onLoaded = { TileImageKeys.put(id, it) },
            settled = settled,
            leaving = leaving,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun BottomActions(
    image: ImageEntity,
    onToggleArchive: () -> Unit,
    onCompress: () -> Unit,
    onInfo: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    ViewerActionBar {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PreviewAction(
                icon = if (image.isArchived) Icons.Outlined.Unarchive else Icons.Outlined.Archive,
                label = if (image.isArchived) "取消归档" else "归档",
                onClick = onToggleArchive,
            )
            PreviewAction(Icons.Outlined.Compress, "压缩", onClick = onCompress)
            PreviewAction(Icons.Outlined.Info, "详情", onClick = onInfo)
            PreviewAction(Icons.Outlined.Download, "保存", onClick = onExport)
            PreviewAction(Icons.Outlined.Delete, "删除", onClick = onDelete)
        }
    }
}

@Composable
private fun CenteredLoading() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        LoadingIndicator(color = Color.White)
    }
}

@Composable
private fun CenteredText(text: String) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyLarge, color = Color.White)
    }
}

/** 库里没有宽高时为 null */
private fun ImageEntity.aspectRatioOrNull(): Float? =
    if (width > 0 && height > 0) width.toFloat() / height else null
