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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.ui.anim.aboveSharedImages
import com.xjw.qalbum.ui.anim.sharedImage
import com.xjw.qalbum.ui.common.formatBytes
import com.xjw.qalbum.ui.common.sourceLabel
import com.xjw.qalbum.ui.components.DeleteImagesDialog
import com.xjw.qalbum.service.cleanup.CompressionCoordinator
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
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
fun ImageDetailScreen(
    imageId: Long,
    onBack: () -> Unit,
    archiveOnly: Boolean = false,
    sharedScope: SharedTransitionScope? = null,
    animatedScope: AnimatedVisibilityScope? = null,
    /** 看图的共享元素转场进行中：顶部信息和底部操作栏画到飞行的图上面 */
    imageTransition: Boolean = false,
    viewModel: ImageDetailViewModel = koinViewModel(),
) {
    // 在组合里同步加载：从网格点开的图第一帧就画出来（共享元素转场要从第一帧就有终点）
    viewModel.load(imageId, archiveOnly)
    val state by viewModel.state.collectAsState()
    val toast by viewModel.toast.collectAsState()
    val context = LocalContext.current
    var showSaveSheet by remember { mutableStateOf(false) }
    val exportSubdirs by viewModel.exportSubdirs.collectAsState()
    val compression = koinInject<CompressionCoordinator>()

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
                onCompress = { compression.start(listOf(s.current.id)) },
                onSelectVariant = viewModel::selectVariant,
                onOpenExternal = {
                    viewModel.prepareOpenExternal { target ->
                        target ?: return@prepareOpenExternal
                        val intent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(target.uri, target.mimeType)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        runCatching {
                            context.startActivity(Intent.createChooser(intent, "打开图片"))
                        }.onFailure {
                            Toast.makeText(context, "没有可用的第三方应用", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                onMoveToTrash = { options -> viewModel.moveCurrentToTrash(options,onExhausted = onBack) },
                onDeletePermanently = { options -> viewModel.deleteCurrentPermanently(options,onExhausted = onBack) },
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
    /** 翻到了这张图（pager 停稳后） */
    onPageSelected: (Long) -> Unit,
    onSelectVariant: (Long) -> Unit,
    onToggleArchive: () -> Unit,
    onExport: () -> Unit,
    onCompress: () -> Unit,
    onOpenExternal: () -> Unit,
    onMoveToTrash: (PictureDeleteOptions) -> Unit,
    onDeletePermanently: (PictureDeleteOptions) -> Unit,
    /** 从归档页打开：归档的图可以在这里删除 */
    archiveOnly: Boolean = false,
    sharedScope: SharedTransitionScope? = null,
    animatedScope: AnimatedVisibilityScope? = null,
    imageTransition: Boolean = false,
) {
    val viewer = remember { ViewerState() }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    val latestOnBack by rememberUpdatedState(onBack)
    val chromeFade = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val chromeSlideIn = MaterialTheme.motionScheme.defaultSpatialSpec<androidx.compose.ui.unit.IntOffset>()
    val chromeSlideOut = MaterialTheme.motionScheme.fastSpatialSpec<androidx.compose.ui.unit.IntOffset>()
    val latestOnPageSelected by rememberUpdatedState(onPageSelected)
    // pager 的页数、key、每页的图都从 pagerIds 读：换窗口时和页码一起改（见 FollowIds）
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
    BackHandler(enabled = viewer.handlesBack, onBack = viewer::back)

    Box(Modifier.fillMaxSize().viewerGestures(viewer) { latestOnBack() }) {
        Box(Modifier.fillMaxSize().viewerLayer(viewer)) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                key = { index -> pagerIds.value[index] },
            ) { page ->
                val id = pagerIds.value[page]
                val currentId = state.ids.getOrNull(state.currentIndex)
                FullscreenPhoto(
                    id = id,
                    // 当前页显示正在选中的版本（合并显示时可在底部版本条切换）
                    fallback = if (id == currentId) state.current else null,
                    entityFor = entityFor,
                    isActive = page == pagerState.currentPage,
                    // 共享元素只挂在当前这张图上（按 id 认，不看 pager 的页码：补齐前后的图时页码会变）
                    shared = id == currentId,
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
                // 窗口化后 ids 只是时间线片段：序号 = 窗口首元素全序 rank + 窗口内下标
                val index = (state.rankOffset + state.currentIndex).coerceIn(0, (state.totalCount - 1).coerceAtLeast(0))
                val image = state.current
                ViewerTopBar(
                    time = image.mtime,
                    info = "${index + 1} / ${state.totalCount} · ${sourceLabel(image.sourceType)} · ${formatBytes(image.size)}",
                    onBack = onBack,
                    backIcon = Icons.AutoMirrored.Outlined.ArrowBack,
                    backLabel = "返回",
                ) {
                    ViewerIconButton(Icons.AutoMirrored.Outlined.OpenInNew, "用其他应用打开", onOpenExternal)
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
                        onToggleArchive = onToggleArchive,
                        onCompress = onCompress,
                        onInfo = viewer::showDetails,
                        onExport = onExport,
                        onDelete = { confirmDelete = true },
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = viewer.detailsVisible,
            enter = slideInVertically(chromeSlideIn) { it } + fadeIn(chromeFade),
            exit = slideOutVertically(chromeSlideOut) { it } + fadeOut(chromeFade),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            PhotoDetailsSheet(
                image = state.current,
                onClose = { viewer.detailsVisible = false },
            )
        }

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
 * 把 [ids] 交给 pager（写进 [pagerIds]，pager 的页数、key、每页的图都从那里读）。换了一份（补齐前后的图、续页、删图）时，
 * 同时把 [pagerState] 挪到正在看的那张图在新 ids 里的位置（那张图不在了就到 [fallbackPage]）。
 * pager 要是先拿到新 ids、页码还没动：它按 key 对位只在当前页前后一百来项里找，找不到就先换成别的图，当前这张图整个重建 ——
 * 共享元素当成新的一张，从格子里再飞一次。从图库靠后的位置点开的图都会这样：窗口补齐后它前面一下多出几百张。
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
    // 当前页用 fallback（已加载的 current，可能是切换到的其他版本）立即显示；相邻页按 id 异步取实体
    val loaded by produceState<ImageEntity?>(initialValue = fallback, key1 = id) {
        if (value == null) value = entityFor(id)
    }
    // 打开的转场结束后长图才自动放大；返回时先缩回整张再飞回格子（看 NavHost 那一层，见 AppNavigation.page）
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
            // 只有当前这张图参与共享元素：翻过页后留在内存里的相邻页不会在返回时一起飞回各自的格子
            imageModifier = Modifier.sharedImage("image-$id", if (shared) sharedScope else null, animatedScope),
            // 网格小图先顶上，放大动画一开始就有图
            placeholderKey = TileImageKeys[id],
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

/** 图片的宽 / 高（库里没记宽高时为 null） */
private fun ImageEntity.aspectRatioOrNull(): Float? =
    if (width > 0 && height > 0) width.toFloat() / height else null
