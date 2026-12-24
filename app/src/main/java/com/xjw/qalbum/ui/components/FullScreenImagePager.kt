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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.LoadingIndicator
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.ui.common.imageMeta
import com.xjw.qalbum.ui.detail.PhotoDetailsSheet
import com.xjw.qalbum.ui.gallery.GalleryTimelineItem.Photo
import com.xjw.qalbum.ui.imageloading.ImageEntityModel

/**
 * 全屏预览，手势与图库的看图页相同（见 [ViewerState]）。
 *
 * - [variantsOf] 给出同一张图的全部版本；[bottomBar] 收到这一页的图与正在显示的版本；
 * - [modelOf] 给出每张图读取的文件，[detailsHeader] 显示在详情最前面；
 * - [onLocate] 把网格换成按时间排列并定位到这一页的图，本来就按时间排列时为 null；
 * - [onShare]、[onSave] 为 null 时不显示对应按钮。
 */
@Composable
internal fun FullScreenImagePager(
    snapshot: PreviewSnapshot,
    onClose: () -> Unit,
    onShare: ((Long) -> Unit)?,
    exportSubdirs: List<String> = emptyList(),
    onCreateSubdir: (String) -> Unit = {},
    onSave: ((image: ImageEntity, subdir: String?, alsoTrash: Boolean) -> Unit)?,
    variantsOf: (suspend (Photo) -> List<Photo>)? = null,
    modelOf: (Photo) -> Any = { ImageEntityModel(it.image) },
    detailsHeader: (@Composable (Photo) -> Unit)? = null,
    onLocate: ((Long) -> Unit)? = null,
    bottomBar: @Composable (page: ImageEntity, shown: ImageEntity) -> Unit,
) {
    if (snapshot.ids.isEmpty()) {
        LaunchedEffect(Unit) { onClose() }
        return
    }
    val pagerState = rememberPreviewPager(snapshot)
    val viewer = remember { ViewerState() }
    var showSaveSheet by remember { mutableStateOf(false) }
    val fade = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val latestOnClose by rememberUpdatedState(onClose)
    // 各页的全部版本，以及正在显示的版本
    var variantCache by remember { mutableStateOf(mapOf<Long, List<Photo>>()) }
    var shownVersions by remember { mutableStateOf(mapOf<Long, Long>()) }
    fun shownOn(photo: Photo): Photo {
        val wanted = shownVersions[photo.image.id] ?: photo.image.id
        return variantCache[photo.image.id]?.firstOrNull { it.image.id == wanted } ?: photo
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        BackHandler(enabled = viewer.handlesBack, onBack = viewer::back)
        Box(Modifier.fillMaxSize().viewerGestures(viewer) { latestOnClose() }) {
            HorizontalPager(
                state = pagerState,
                key = { snapshot.ids[it] },
                modifier = Modifier.fillMaxSize().viewerLayer(viewer),
            ) { page ->
                val shown = snapshot[page]?.let(::shownOn)
                if (shown == null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingIndicator(color = Color.White) }
                    return@HorizontalPager
                }
                ZoomableImage(
                    model = modelOf(shown),
                    contentDescription = shown.image.filename,
                    modifier = Modifier.fillMaxSize(),
                    stateKey = shown.image.id,
                    isActive = page == pagerState.currentPage,
                    resetSignal = viewer.zoomReset,
                    onTap = viewer::toggleChrome,
                    onZoomChanged = { if (page == pagerState.currentPage) viewer.zoom = it },
                )
            }

            val page = pagerState.currentPage.coerceIn(0, snapshot.ids.lastIndex)
            val photo = snapshot[page] ?: return@Box
            if (variantsOf != null) {
                LaunchedEffect(photo.image.id, snapshot.revision) { variantCache = variantCache + (photo.image.id to variantsOf(photo)) }
            }
            val variants = variantCache[photo.image.id].orEmpty()
            val shown = shownOn(photo)
            val current = shown.image

            AnimatedVisibility(
                visible = viewer.chromeShown,
                enter = fadeIn(fade),
                exit = fadeOut(fade),
                modifier = Modifier.align(Alignment.TopCenter),
            ) {
                ViewerTopBar(time = current.mtime, info = "${page + 1}/${snapshot.ids.size} · ${imageMeta(current)}", onBack = onClose) {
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
                            variants = variants.map { it.image },
                            modelOf = { image -> modelOf(variants.first { it.image.id == image.id }) },
                            currentId = current.id,
                            onSelect = { id -> shownVersions = shownVersions + (photo.image.id to id) },
                        )
                    }
                    ViewerActionBar { bottomBar(photo.image, current) }
                }
            }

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
                    onLocate = onLocate?.let { locate -> { viewer.locate(); locate(photo.image.id) } },
                    header = detailsHeader?.let { content -> { content(shown) } },
                )
            }
            LocatingIndicator(viewer)

            if (showSaveSheet && onSave != null) {
                SaveToAlbumSheet(
                    imageCount = 1,
                    subdirs = exportSubdirs,
                    onCreateSubdir = onCreateSubdir,
                    onDismiss = { showSaveSheet = false },
                    onConfirm = { subdir, alsoTrash ->
                        showSaveSheet = false
                        onSave(current, subdir, alsoTrash)
                    },
                    allowTrash = !current.isArchived,
                )
            }
        }
    }
}
