package com.xjw.qalbum.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.paging.ItemSnapshotList
import androidx.paging.LoadState
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import androidx.paging.compose.LazyPagingItems
import coil3.compose.AsyncImage
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.ui.anim.sharedImage
import com.xjw.qalbum.ui.common.formatBytes
import com.xjw.qalbum.ui.gallery.GalleryTimelineItem
import com.xjw.qalbum.ui.gallery.Located
import com.xjw.qalbum.ui.gallery.groupTitle
import com.xjw.qalbum.ui.detail.OpeningImage
import com.xjw.qalbum.ui.imageloading.ImageEntityModel
import com.xjw.qalbum.ui.imageloading.TileImageKeys

@Immutable
data class PhotoBadges(
    /** 已归档 */
    val archived: Boolean = true,
    /** 超过这个大小时显示，null 为不显示 */
    val largeThresholdBytes: Long? = null,
    /** 显示文件大小 */
    val size: Boolean = false,
    /** 显示版本数，大小按全部版本合计 */
    val stack: Boolean = false,
)

/**
 * 照片网格，各页面共用。
 *
 * - 提供 [sectionIds] 时，点分组标题选中或取消整组；
 * - 长按进入选择，按住拖动连续勾选，往回拖恢复原状，在边缘自动滚动；
 * - 双指捏合调整列数，提供 [directory] 时显示快速滚动条；
 * - [located] 的图片加载好后滚动到屏幕中间并描边标出，同时回调 [onLocated]。
 */
@Composable
fun PhotoGrid(
    items: LazyPagingItems<GalleryTimelineItem>,
    columns: Int,
    selectedIds: Set<Long>,
    onOpen: (GalleryTimelineItem.Photo) -> Unit,
    onSelectedIdsChange: (Set<Long>) -> Unit,
    modifier: Modifier = Modifier,
    gridState: LazyGridState = rememberLazyGridState(),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    onColumnsChange: ((Int) -> Unit)? = null,
    minColumns: Int = 2,
    maxColumns: Int = 8,
    badges: PhotoBadges = PhotoBadges(),
    sectionIds: (suspend (group: Long) -> Collection<Long>)? = null,
    directory: ScrollDirectory? = null,
    fastScroll: Boolean = false,
    located: Located? = null,
    onLocated: () -> Unit = {},
    sharedScope: SharedTransitionScope? = null,
    animatedScope: AnimatedVisibilityScope? = null,
    /** 格子显示的内容，默认是图片的小版本 */
    tileModel: (GalleryTimelineItem.Photo) -> Any = { ImageEntityModel(it.image, tile = true) },
    /** 额外的角标，选择时不显示 */
    tileOverlay: (@Composable BoxScope.(GalleryTimelineItem.Photo) -> Unit)? = null,
    leadingContent: (LazyGridScope.() -> Unit)? = null,
) {
    val selectionMode = selectedIds.isNotEmpty()
    // 只在手势里读取，用普通 HashMap，滚动时不必写快照
    val photoBounds = remember { HashMap<Long, Rect>() }
    var containerBounds by remember { mutableStateOf(Rect.Zero) }
    // 手势协程只在 key 变化时重启，用这些状态读取最新值
    val currentColumns by rememberUpdatedState(columns)
    val currentOnColumns by rememberUpdatedState(onColumnsChange)
    val currentSelected by rememberUpdatedState(selectedIds)
    val currentOnChange by rememberUpdatedState(onSelectedIdsChange)
    val currentSectionIds by rememberUpdatedState(sectionIds)
    // 顶栏盖在网格上时，到它的下沿才开始自动滚动
    val topInset by rememberUpdatedState(contentPadding.calculateTopPadding())
    val haptic = LocalHapticFeedback.current
    val layoutDirection = LocalLayoutDirection.current
    val scope = rememberCoroutineScope()
    // 分组标题对应的图片，选择时按需查询并缓存
    val sectionMembers = remember { mutableStateMapOf<String, Set<Long>>() }
    LaunchedEffect(selectionMode) { if (!selectionMode) sectionMembers.clear() }

    fun sectionKey(header: GalleryTimelineItem.Header) = "${header.group}|${header.label}"

    fun toggleSection(header: GalleryTimelineItem.Header) {
        val query = currentSectionIds ?: return
        scope.launch {
            val key = sectionKey(header)
            val members = sectionMembers[key] ?: query(header.group).toSet().also { sectionMembers[key] = it }
            if (members.isEmpty()) return@launch
            val current = currentSelected
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            currentOnChange(if (current.containsAll(members)) current - members else current + members)
        }
    }

    /** 网格位置对应的分页位置。分页项前可能有几个其他项，往前找到同一张图 */
    fun pagingIndexOf(gridIndex: Int, id: Long): Int? =
        (minOf(gridIndex, items.itemCount - 1) downTo maxOf(0, gridIndex - MAX_LEADING_ITEMS)).firstOrNull { index ->
            (items.peekOrNull(index) as? GalleryTimelineItem.Photo)?.image?.id == id
        }

    /** 手指所在的图片，只看可见项 */
    fun photoIndexAt(position: Offset): Int? {
        val root = position + Offset(containerBounds.left, containerBounds.top)
        val info = gridState.layoutInfo.visibleItemsInfo.firstOrNull { info ->
            val id = info.key as? Long ?: return@firstOrNull false
            photoBounds[id]?.contains(root) == true
        } ?: return null
        return pagingIndexOf(info.index, info.key as Long)
    }

    /** 两个位置之间已加载的图片，超出范围的不算 */
    fun idsBetween(from: Int, to: Int): Set<Long> {
        val ids = HashSet<Long>()
        for (index in minOf(from, to)..maxOf(from, to)) {
            (items.peekOrNull(index) as? GalleryTimelineItem.Photo)?.let { ids += it.image.id }
        }
        return ids
    }

    val gridPadding = PaddingValues(
        start = contentPadding.calculateStartPadding(layoutDirection) + GRID_SPACING,
        end = contentPadding.calculateEndPadding(layoutDirection) + GRID_SPACING,
        top = contentPadding.calculateTopPadding() + GRID_SPACING,
        bottom = contentPadding.calculateBottomPadding() + 16.dp,
    )
    val scroller = rememberFastScrollState(gridState, directory, columns, gridPadding)
    // 与已加载的内容对得上的目录。只按它排布，加载新的一页后就不必重算前面几十万项占了几行。
    // 刷新时新目录先到，图片换上之前仍用原来的：换成别的排法，前面的每个标题都会让行号错开
    val currentDirectory by rememberUpdatedState(directory)
    val fittingDirectory by remember(items) {
        var used: ScrollDirectory? = null
        derivedStateOf { listOf(currentDirectory, used).firstOrNull { it?.fits(items.itemSnapshotList) == true }.also { used = it } }
    }
    LoadVisible(items, gridState, scroller)
    // 除不尽时各列差一像素，都按同一个大小取图，换了列也不必重新加载
    val tilePixels = LocalWindowInfo.current.containerSize.width / columns
    val outline = rememberLocating(located, items, gridState, columns, onLocated)
    // 只在格子里读取，变化时不必重建整个网格
    val locatedId by rememberUpdatedState(located?.id)

    Box(modifier.fillMaxSize().then(if (fastScroll) Modifier.fastScroll(scroller) else Modifier)) {
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(columns),
            contentPadding = gridPadding,
            verticalArrangement = Arrangement.spacedBy(GRID_SPACING),
            horizontalArrangement = Arrangement.spacedBy(GRID_SPACING),
            modifier = Modifier
                .fillMaxSize()
                .onGloballyPositioned { containerBounds = it.boundsInRoot() }
                .then(
                    if (onColumnsChange == null) {
                        Modifier
                    } else {
                        Modifier.pointerInput(Unit) {
                            awaitEachGesture {
                                var startDistance = 0f
                                var changed = false
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val pressed = event.changes.filter { it.pressed }
                                    if (pressed.isEmpty()) break
                                    // 只按下一根手指时继续等
                                    if (pressed.size < 2) {
                                        startDistance = 0f
                                        continue
                                    }
                                    // 捏合时不滚动，也不算长按或单击
                                    event.changes.forEach { it.consume() }
                                    val distance = (pressed[0].position - pressed[1].position).getDistance()
                                    if (startDistance == 0f) startDistance = distance
                                    val ratio = if (startDistance == 0f) 1f else distance / startDistance
                                    if (!changed) {
                                        when {
                                            ratio > 1.16f -> {
                                                currentOnColumns?.invoke((currentColumns - 1).coerceIn(minColumns, maxColumns))
                                                changed = true
                                            }
                                            ratio < 0.86f -> {
                                                currentOnColumns?.invoke((currentColumns + 1).coerceIn(minColumns, maxColumns))
                                                changed = true
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    },
                )
                // 长按后拖动勾选。在 Initial 阶段先拿到事件：长按成立前不消费，单击与滚动照常；成立后独占到抬起
                .pointerInput(Unit) {
                    val slop = viewConfiguration.touchSlop
                    val edge = 72.dp.toPx()
                    val maxStep = 26.dp.toPx()
                    coroutineScope {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            val notLongPress = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val change = event.changes.firstOrNull { it.id == down.id }
                                    if (change == null || !change.pressed || change.isConsumed) break
                                    if (event.changes.size > 1) break
                                    if ((change.position - down.position).getDistance() > slop) break
                                }
                                true
                            }
                            if (notLongPress != null || scroller.dragging) return@awaitEachGesture
                            val startIndex = photoIndexAt(down.position) ?: return@awaitEachGesture
                            val startId = (items.peekOrNull(startIndex) as? GalleryTimelineItem.Photo)?.image?.id ?: return@awaitEachGesture
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            // 以拖动前的选择为准加上或减去整段，范围缩小时恢复原状
                            val base = currentSelected
                            val selecting = startId !in base
                            var endIndex = startIndex
                            fun applyRange() {
                                val range = idsBetween(startIndex, endIndex)
                                currentOnChange(if (selecting) base + range else base - range)
                            }
                            applyRange()
                            var pointer = down.position
                            fun follow() {
                                val index = photoIndexAt(pointer) ?: return
                                if (index == endIndex) return
                                endIndex = index
                                haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                                applyRange()
                            }
                            val autoScroll = launch {
                                while (isActive) {
                                    val top = topInset.toPx() + edge
                                    val step = when {
                                        pointer.y < top -> -maxStep * (top - pointer.y) / edge
                                        pointer.y > size.height - edge -> maxStep * (pointer.y - (size.height - edge)) / edge
                                        else -> 0f
                                    }
                                    if (step != 0f) {
                                        gridState.scrollBy(step)
                                        follow()
                                    }
                                    delay(16)
                                }
                            }
                            try {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    change.consume()
                                    if (!change.pressed) break
                                    pointer = change.position
                                    follow()
                                }
                            } finally {
                                autoScroll.cancel()
                            }
                        }
                    }
                },
        ) {
            leadingContent?.invoke(this)

            // 没有对得上的目录时，按已加载的内容排
            val plan = fittingDirectory
            val loaded = if (plan == null) items.itemSnapshotList else null
            fun isHeader(index: Int): Boolean = plan?.isHeader(index) ?: (loaded?.get(index) is GalleryTimelineItem.Header)
            items(
                count = plan?.size ?: items.itemCount,
                key = { index ->
                    when (val item = items.peekOrNull(index)) {
                        is GalleryTimelineItem.Header -> "group-${item.group}"
                        is GalleryTimelineItem.Photo -> item.image.id
                        null -> "loading-$index"
                    }
                },
                span = { index -> if (isHeader(index)) GridItemSpan(maxLineSpan) else GridItemSpan(1) },
                contentType = { index -> if (isHeader(index)) "header" else if (items.peekOrNull(index) == null) "loading" else "photo" },
            ) { index ->
                when (val item = items.peekOrNull(index)) {
                    is GalleryTimelineItem.Header -> {
                        val selectable = sectionIds != null
                        val key = sectionKey(item)
                        val members = sectionMembers[key]
                        if (selectable && selectionMode && members == null) {
                            LaunchedEffect(key) { sectionMembers[key] = sectionIds(item.group).toSet() }
                        }
                        PhotoSectionHeader(
                            label = item.label,
                            selectionMode = selectable && selectionMode,
                            checked = !members.isNullOrEmpty() && selectedIds.containsAll(members),
                            onClick = if (selectable) { { toggleSection(item) } } else null,
                            modifier = Modifier.animateItem(fadeInSpec = null),
                        )
                    }
                    is GalleryTimelineItem.Photo -> {
                        val image = item.image
                        val id = image.id
                        DisposableEffect(id) { onDispose { photoBounds.remove(id) } }
                        val selected = id in selectedIds
                        // 翻得太快时先不加载图片，已经显示的留着
                        val showImage = remember(id) { mutableStateOf(false) }
                        if (!scroller.skimming) showImage.value = true
                        PhotoTile(
                            image = image,
                            model = tileModel(item),
                            pixels = tilePixels,
                            selected = selected,
                            selectionMode = selectionMode,
                            badges = badges,
                            showImage = showImage.value,
                            // 可能是在大图里翻到的，没有小图，先用看过的顶上
                            placeholder = if (id == locatedId) TileImageKeys[id] else null,
                            overlay = tileOverlay?.let { content -> { content(item) } },
                            modifier = Modifier
                                // 新格子直接出现：占位的格子换成图片时，从透明淡入会闪一下底色
                                .animateItem(fadeInSpec = null)
                                .onGloballyPositioned { photoBounds[id] = it.boundsInRoot() }
                                .then(if (id == locatedId) Modifier.outlined(MaterialTheme.colorScheme.primary) { outline.value } else Modifier),
                            onClick = {
                                if (selectionMode) {
                                    onSelectedIdsChange(if (selected) selectedIds - id else selectedIds + id)
                                } else {
                                    OpeningImage.set(image)
                                    onOpen(item)
                                }
                            },
                            onLongClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onSelectedIdsChange(selectedIds + id)
                            },
                            sharedScope = sharedScope,
                            animatedScope = animatedScope,
                        )
                    }
                    null -> {
                        val group = plan?.headerAt(index)
                        if (group != null) {
                            PhotoSectionHeader(groupTitle(group.label, group.count))
                        } else {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(1f)
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                            )
                        }
                    }
                }
            }
        }

        if (fastScroll) FastScrollbar(scroller)
    }
}

/**
 * 按看得见的位置加载前后的页，格子里只取已有的内容。网格可能在屏幕外多排一些，按它们加载的话，刷新后看得见的反而是占位，
 * 离得远时还会两头来回加载，停不下来
 */
@Composable
private fun LoadVisible(items: LazyPagingItems<GalleryTimelineItem>, gridState: LazyGridState, scroller: FastScrollState) {
    LaunchedEffect(items, gridState, scroller) {
        snapshotFlow {
            val visible = gridState.layoutInfo.visibleItemsInfo
            // 换了新的清单要重新取一次，但等排好以后：刚换上时，可见的位置还是旧的
            val list = Snapshot.withoutReadObservation { items.itemSnapshotList }
            // 翻得太快时不必加载
            if (visible.isEmpty() || scroller.skimming) null else Triple(visible.first().index, visible.last().index, System.identityHashCode(list))
        }.filterNotNull().collect { (first, last) ->
            val before = (gridState.layoutInfo.totalItemsCount - items.itemCount).coerceAtLeast(0)
            // 刷新时以最后取的为中心，所以中间的放在最后
            for (index in intArrayOf(first, last, (first + last) / 2)) if (index - before in 0 until items.itemCount) items[index - before]
        }
    }
}

/** 加载完了，一项也没有。网格的内容里直接读数量的话，每加载一页都要整个重排 */
@Composable
fun LazyPagingItems<*>.rememberEmpty(): State<Boolean> =
    remember(this) { derivedStateOf { itemCount == 0 && loadState.refresh is LoadState.NotLoading } }

/** 换了排序或筛选（[key]）后回到顶部，旋转屏幕与返回不算；[locating] 时由网格滚动到那张图 */
@Composable
fun ReturnToTop(gridState: LazyGridState, key: String, locating: () -> Boolean = { false }) {
    var shown by rememberSaveable { mutableStateOf(key) }
    LaunchedEffect(key) {
        if (key != shown) {
            shown = key
            // scrollToItem 会等到网格出现才滚动，那时可能已经定位好了
            if (!locating()) gridState.requestScrollToItem(0)
        }
    }
}

/** 换过排序的那一帧就停在 [located] 附近，返回描边的透明度，几秒后淡出 */
@Composable
private fun rememberLocating(
    located: Located?, items: LazyPagingItems<GalleryTimelineItem>, gridState: LazyGridState, columns: Int, onLocated: () -> Unit,
): Animatable<Float, *> {
    val outline = remember { Animatable(0f) }
    val window = LocalWindowInfo.current.containerSize
    val currentOnLocated by rememberUpdatedState(onLocated)
    val loaded by remember(items, located) { derivedStateOf { located?.isIn(items.itemSnapshotList) == true } }
    if (located != null && loaded) {
        DisposableEffect(located.id) {
            // 没算分组前面的筛选条等几项，最多差一行
            val above = (window.height * GRID_SHARE - window.width / columns) / 2
            gridState.requestScrollToItem(located.position.coerceAtLeast(0), -above.toInt().coerceAtLeast(0))
            currentOnLocated()
            onDispose { located.finish() }
        }
        LaunchedEffect(located.id) {
            outline.snapTo(1f)
            delay(OUTLINE_MS)
            outline.animateTo(0f)
            located.finish()
        }
    }
    return outline
}

/** 沿内侧描边，里面衬一道白线，深色图上也看得清；[alpha] 只在绘制时读取 */
private fun Modifier.outlined(color: Color, alpha: () -> Float): Modifier = drawWithContent {
    drawContent()
    fun line(color: Color, inset: Dp, width: Dp) {
        val edge = (inset + width / 2).toPx()
        drawRect(color, Offset(edge, edge), Size(size.width - edge * 2, size.height - edge * 2), alpha(), Stroke(width.toPx()))
    }
    line(Color.White, 4.dp, 2.dp)
    line(color, 0.dp, 4.dp)
}

/** 分组标题，点击选中或取消整组 */
@Composable
fun PhotoSectionHeader(
    label: String,
    modifier: Modifier = Modifier,
    selectionMode: Boolean = false,
    checked: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (onClick == null) {
                    Modifier
                } else {
                    Modifier
                        .clickable(onClickLabel = if (checked) "取消选择这一组" else "选择这一组", onClick = onClick)
                        .semantics { if (selectionMode) this.selected = checked }
                },
            )
            .heightIn(min = SECTION_HEADER_HEIGHT)
            .padding(start = 14.dp, top = 12.dp, end = 10.dp, bottom = 4.dp),
    ) {
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmallEmphasized,
            color = MaterialTheme.colorScheme.onSurface,
        )
        SelectionMark(visible = selectionMode, selected = checked)
    }
}

@Composable
fun PhotoTile(
    image: ImageEntity,
    model: Any = ImageEntityModel(image, tile = true),
    /** 按多大取图 */
    pixels: Int,
    selected: Boolean,
    selectionMode: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    badges: PhotoBadges = PhotoBadges(),
    showImage: Boolean = true,
    placeholder: MemoryCache.Key? = null,
    overlay: (@Composable BoxScope.() -> Unit)? = null,
    sharedScope: SharedTransitionScope? = null,
    animatedScope: AnimatedVisibilityScope? = null,
) {
    val context = LocalContext.current
    val spatial = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    val scale by animateFloatAsState(if (selected) 0.86f else 1f, spatial, label = "tileScale")
    val corner: Dp by animateDpAsState(
        if (selected) 16.dp else 0.dp,
        MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "tileCorner",
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .semantics { this.selected = selected }
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            // 弹簧回弹可能短暂为负，负圆角会抛异常
            .clip(RoundedCornerShape(corner.coerceAtLeast(0.dp)))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            // 长按由网格处理，这里只响应单击；保留长按供无障碍使用
            .clickable(onClick = onClick)
            .semantics { onLongClick(label = "选择") { onLongClick(); true } },
    ) {
        if (showImage) {
            // 优先读同一张图更小的版本
            AsyncImage(
                model = ImageRequest.Builder(context).data(model).size(pixels).placeholderMemoryCacheKey(placeholder).crossfade(true).build(),
                contentDescription = image.filename,
                contentScale = ContentScale.Crop,
                // 记下小图的缓存键，看图页用作占位图
                onSuccess = { state -> state.result.memoryCacheKey?.let { TileImageKeys.put(image.id, it) } },
                modifier = Modifier
                    .fillMaxSize()
                    .sharedImage("image-${image.id}", sharedScope, animatedScope),
            )
        }
        val showInfoBadges = !selectionMode
        // 合并显示时按全部版本合计
        val stacked = badges.stack && image.variantGroup != null && image.variantCount >= 2
        val bytes = if (stacked) image.variantBytes else image.size
        if (showInfoBadges && badges.archived && image.isArchived) {
            TileIconBadge(Icons.Outlined.Archive, Modifier.align(Alignment.TopStart))
        }
        val threshold = badges.largeThresholdBytes
        if (showInfoBadges && threshold != null && bytes > threshold) {
            TileTextBadge("MB+", Modifier.align(Alignment.TopEnd))
        }
        if (showInfoBadges && stacked) {
            // 显示大小时放到右上角：列数多时底部放不下两个
            TileStackBadge(image.variantCount, Modifier.align(if (badges.size) Alignment.TopEnd else Alignment.BottomStart).padding(5.dp))
        }
        if (badges.size) {
            TileTextBadge(formatBytes(bytes), Modifier.align(Alignment.BottomEnd))
        }
        if (showInfoBadges) overlay?.invoke(this)
        SelectionMark(
            visible = selectionMode,
            selected = selected,
            modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
        )
    }
}

@Composable
fun SelectionMark(visible: Boolean, selected: Boolean, modifier: Modifier = Modifier) {
    val spatial = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    val effects = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = scaleIn(spatial) + fadeIn(effects),
        exit = scaleOut(spatial) + fadeOut(effects),
    ) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(if (selected) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.28f))
                .border(2.dp, if (selected) MaterialTheme.colorScheme.primary else Color.White, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedVisibility(visible = selected, enter = scaleIn(spatial), exit = scaleOut(spatial)) {
                Icon(
                    Icons.Outlined.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
fun TileTextBadge(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = Color.White,
        maxLines = 1,
        modifier = modifier
            .padding(5.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(Color.Black.copy(alpha = 0.48f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/** 版本数角标 */
@Composable
fun TileStackBadge(count: Int, modifier: Modifier = Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(Color.Black.copy(alpha = 0.48f))
            .padding(start = 4.dp, end = 6.dp, top = 2.dp, bottom = 2.dp)
            .semantics(mergeDescendants = true) { contentDescription = "共 $count 个版本" },
    ) {
        Icon(Icons.Filled.PhotoLibrary, contentDescription = null, tint = Color.White, modifier = Modifier.size(12.dp))
        Spacer(Modifier.width(3.dp))
        Text("$count", style = MaterialTheme.typography.labelSmall, color = Color.White, maxLines = 1)
    }
}

@Composable
private fun TileIconBadge(icon: ImageVector, modifier: Modifier = Modifier) {
    Icon(
        icon,
        contentDescription = null,
        modifier = modifier
            .padding(5.dp)
            .size(20.dp)
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.42f))
            .padding(3.dp),
        tint = Color.White,
    )
}

/** 图片之间与网格边缘的间隔 */
internal val GRID_SPACING = 2.dp

/** 分组标题的高度，字体放得很大时会更高 */
internal val SECTION_HEADER_HEIGHT = 52.dp

/** 除去顶栏与底栏，网格约占屏幕高度的比例 */
private const val GRID_SHARE = 0.7f

/** 定位后描边显示的时间 */
private const val OUTLINE_MS = 1_500L

/** 分页项之前其他项的上限 */
private const val MAX_LEADING_ITEMS = 8

/** 已加载的每一项是标题还是图片，都与目录一致。刷新时目录先到，处理到一半的图片也可能已经不在，这时对不上 */
private fun ScrollDirectory.fits(loaded: ItemSnapshotList<GalleryTimelineItem>): Boolean =
    size == loaded.size && loaded.items.indices.all { (loaded.items[it] is GalleryTimelineItem.Header) == isHeader(loaded.placeholdersBefore + it) }

/** 超出范围时当作占位。删掉一批图后，网格可能仍按旧的数量询问，直接 peek 会越界崩溃 */
private fun <T : Any> LazyPagingItems<T>.peekOrNull(index: Int): T? = if (index in 0 until itemCount) peek(index) else null
