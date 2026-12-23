package com.xjw.qalbum.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.ui.common.imageMeta
import com.xjw.qalbum.ui.detail.PhotoDetailsSheet
import com.xjw.qalbum.ui.imageloading.ImageEntityModel

/**
 * 全屏图片预览：左右滑动切换、双指 / 双击缩放（见 [ZoomableImage]），单击显隐浮层。
 * 竖向手势见 [ViewerState]，与图库看图页一致。
 * 顶部「关闭 + 时间 + 详情 + 保存 + 分享」；底部操作由调用方经 [bottomBar] 提供，
 * 放在胶囊形浮动操作栏里（清理规则页：归档 / 压缩 / 移入回收站；聊天来源：归档 / 压缩 / 删除等）。
 *
 * 「详情」复用 [PhotoDetailsSheet]，从底部滑入；点详情卡以外任意处关闭。
 * [images] 是预览时的快照（调用方负责取已加载的有限集合；删除后传入新列表即可）。
 * 提供 [variantsOf] 时（合并显示），底部出现版本条，可切换显示同一张图的其他版本；[refreshKey] 变化时重新取版本
 * （例如归档状态变了）。[bottomBar] 拿到的是正在显示的那个版本。
 * [onShare] / [onSave] 为 null 时不显示分享 / 保存；[modelOf] 给出每张图读哪个文件（回收站里的图读回收站的文件），
 * [detailsHeader] 显示在详情卡的文件信息之前。
 */
@Composable
internal fun FullScreenImagePager(
    images: List<ImageEntity>,
    startIndex: Int,
    onClose: () -> Unit,
    onShare: ((Long) -> Unit)?,
    exportSubdirs: List<String> = emptyList(),
    onCreateSubdir: (String) -> Unit = {},
    onSave: ((id: Long, subdir: String?, alsoTrash: Boolean) -> Unit)?,
    variantsOf: (suspend (ImageEntity) -> List<ImageEntity>)? = null,
    refreshKey: Any? = null,
    modelOf: (ImageEntity) -> Any = { ImageEntityModel(it) },
    detailsHeader: (@Composable (ImageEntity) -> Unit)? = null,
    bottomBar: @Composable (current: ImageEntity) -> Unit,
) {
    if (images.isEmpty()) {
        LaunchedEffect(Unit) { onClose() }
        return
    }
    val pagerState = rememberPagerState(initialPage = startIndex.coerceIn(0, images.lastIndex)) { images.size }
    val viewer = remember { ViewerState() }
    var showSaveSheet by remember { mutableStateOf(false) }
    val fade = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val latestOnClose by rememberUpdatedState(onClose)
    // 合并显示：各页的全部版本，以及每页正在显示的版本（页图片 id → 版本 id）
    var variantCache by remember { mutableStateOf(mapOf<Long, List<ImageEntity>>()) }
    var shownVersions by remember { mutableStateOf(mapOf<Long, Long>()) }
    fun shownOn(pageImage: ImageEntity): ImageEntity {
        val wanted = shownVersions[pageImage.id] ?: pageImage.id
        return variantCache[pageImage.id]?.firstOrNull { it.id == wanted } ?: pageImage
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        BackHandler(enabled = viewer.handlesBack, onBack = viewer::back)
        Box(Modifier.fillMaxSize().viewerGestures(viewer) { latestOnClose() }) {
            HorizontalPager(
                state = pagerState,
                key = { images[it].id },
                modifier = Modifier.fillMaxSize().viewerLayer(viewer),
            ) { page ->
                val shown = shownOn(images[page])
                ZoomableImage(
                    model = modelOf(shown),
                    contentDescription = shown.filename,
                    modifier = Modifier.fillMaxSize(),
                    stateKey = shown.id,
                    isActive = page == pagerState.currentPage,
                    resetSignal = viewer.zoomReset,
                    onTap = viewer::toggleChrome,
                    onZoomChanged = { if (page == pagerState.currentPage) viewer.zoom = it },
                )
            }

            val page = pagerState.currentPage.coerceIn(0, images.lastIndex)
            val pageImage = images[page]
            if (variantsOf != null) {
                LaunchedEffect(pageImage.id, refreshKey) { variantCache = variantCache + (pageImage.id to variantsOf(pageImage)) }
            }
            val variants = variantCache[pageImage.id].orEmpty()
            val current = shownOn(pageImage)

            AnimatedVisibility(
                visible = viewer.chromeShown,
                enter = fadeIn(fade),
                exit = fadeOut(fade),
                modifier = Modifier.align(Alignment.TopCenter),
            ) {
                ViewerTopBar(time = current.mtime, info = "${page + 1}/${images.size} · ${imageMeta(current)}", onBack = onClose) {
                    ViewerIconButton(Icons.Outlined.Info, "详情", viewer::showDetails)
                    if (onSave != null) ViewerIconButton(Icons.Outlined.Download, "保存") { showSaveSheet = true }
                    if (onShare != null) ViewerIconButton(Icons.Outlined.Share, "分享") { onShare(current.id) }
                }
            }

            AnimatedVisibility(
                visible = viewer.chromeShown && !viewer.detailsVisible,
                enter = slideInVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) { it / 2 } + fadeIn(fade),
                exit = slideOutVertically(MaterialTheme.motionScheme.fastSpatialSpec()) { it / 2 } + fadeOut(fade),
                modifier = Modifier.align(Alignment.BottomCenter),
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (variants.size >= 2) {
                        VariantStrip(
                            variants = variants,
                            modelOf = modelOf,
                            currentId = current.id,
                            onSelect = { id -> shownVersions = shownVersions + (pageImage.id to id) },
                        )
                    }
                    ViewerActionBar { bottomBar(current) }
                }
            }

            // 「查看详情」：复用图库详情卡（文件信息 + QQ 来源），从底部滑入
            if (viewer.detailsVisible) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                            viewer.detailsVisible = false
                        },
                )
            }
            AnimatedVisibility(
                visible = viewer.detailsVisible,
                enter = slideInVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) { it } + fadeIn(fade),
                exit = slideOutVertically(MaterialTheme.motionScheme.fastSpatialSpec()) { it } + fadeOut(fade),
                modifier = Modifier.align(Alignment.BottomCenter),
            ) {
                PhotoDetailsSheet(
                    image = current,
                    onClose = { viewer.detailsVisible = false },
                    header = detailsHeader?.let { content -> { content(current) } },
                )
            }

            if (showSaveSheet && onSave != null) {
                SaveToAlbumSheet(
                    imageCount = 1,
                    subdirs = exportSubdirs,
                    onCreateSubdir = onCreateSubdir,
                    onDismiss = { showSaveSheet = false },
                    onConfirm = { subdir, alsoTrash ->
                        showSaveSheet = false
                        onSave(current.id, subdir, alsoTrash)
                    },
                    allowTrash = !current.isArchived,
                )
            }
        }
    }
}
