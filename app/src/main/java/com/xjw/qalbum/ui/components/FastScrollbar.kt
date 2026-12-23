package com.xjw.qalbum.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.UnfoldMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.BitSet
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/** 网格的目录，按显示顺序的各个分组。网格按它排布，快速滚动条按它换算位置 */
@Immutable
data class ScrollDirectory(val entries: List<Entry>) {
    /** 一个分组：张数、名称、轨道上的刻度（与上一组相同时为 null） */
    data class Entry(val count: Int, val label: String, val mark: String?)

    /** 各分组的标题在网格里的位置，后面是这组的图片；最后多一个总数 */
    internal val headers: IntArray = entries.runningFold(0) { at, entry -> at + 1 + entry.count }.toIntArray()

    /** 网格的项数，包括标题 */
    val size: Int get() = headers.last()

    /** 排布几十万项时逐项查询，不用二分查找 */
    private val headerBits = BitSet(size).also { bits -> headers.forEach { if (it < size) bits.set(it) } }

    fun isHeader(index: Int): Boolean = headerBits[index]

    /** 网格第 [index] 项是哪个分组的标题，是图片时为 null */
    fun headerAt(index: Int): Entry? = entries.getOrNull(headers.binarySearch(index))
}

/** 每行 [columns] 张、行高 [row]、标题高 [header]（像素）时，网格位置与高度的换算 */
internal class GridHeights(private val directory: ScrollDirectory, private val columns: Int, private val row: Int, private val header: Int) {
    private val headers = directory.headers

    /** 各分组的顶边，最后多一个总高度 */
    private val tops = directory.entries
        .runningFold(0L) { top, entry -> top + header + (entry.count + columns - 1L) / columns * row }.toLongArray()

    val total: Long get() = tops.last()

    /** 网格第 [index] 项的顶边 */
    fun topOf(index: Int): Long {
        val group = floor(headers.binarySearch(index))
        val photo = index - headers[group] - 1
        return tops[group] + if (photo < 0) 0L else header + photo / columns * row.toLong()
    }

    /** 高度 [y] 处的一行，以及它的顶边到 [y] 的距离 */
    fun itemAt(y: Long): Pair<Int, Int> {
        val group = groupAt(y)
        val below = (y - tops[group]).toInt()
        if (below < header) return headers[group] to below
        return headers[group] + 1 + (below - header) / row * columns to (below - header) % row
    }

    fun entryAt(y: Long): ScrollDirectory.Entry? = directory.entries.getOrNull(groupAt(y))

    /** 有刻度的分组：顶边与文字 */
    val marks: List<Pair<Long, String>> = directory.entries.mapIndexedNotNull { index, entry -> entry.mark?.let { tops[index] to it } }

    private fun groupAt(y: Long): Int = floor(tops.binarySearch(y)).coerceIn(0, maxOf(0, directory.entries.lastIndex))

    /** 二分查找没有正好命中时取前一个 */
    private fun floor(found: Int): Int = if (found < 0) -found - 2 else found
}

/**
 * 手指每移动一像素滚过多少像素。[full] 是手指在把手附近时的速度，[away] 是手指离右边缘的距离（dp）：
 * 往左移开后逐渐放慢，最慢时与直接滑动网格一样
 */
internal fun dragSpeed(full: Double, away: Float): Double {
    val slowed = ((away - SLOW_FROM) / SLOW_SPAN).coerceIn(0f, 1f)
    return full.pow(1.0 - slowed * slowed)
}

/** 快速滚动条的状态。位置按网格的实际高度连续换算，手指在把手附近时把手始终跟着它 */
@Stable
class FastScrollState internal constructor(
    private val grid: LazyGridState,
    private val density: Density,
    private val haptic: HapticFeedback,
    currentDirectory: State<ScrollDirectory?>,
    currentColumns: State<Int>,
    currentPadding: State<PaddingValues>,
) {
    private val directory by currentDirectory
    private val columns by currentColumns
    private val padding by currentPadding

    /** 正在拖动把手 */
    var dragging by mutableStateOf(false)
        private set

    /** 拖得太快，图片一闪而过，先不加载 */
    var skimming by mutableStateOf(false)
        private set

    internal var size by mutableStateOf(IntSize.Zero)
    private var shown by mutableStateOf(false)

    /** 拖动到的距离，可以超出两端，手指折回来到把手上才重新跟着走 */
    private var dragged by mutableDoubleStateOf(0.0)

    /** 拖动时手指的位置 */
    internal var finger by mutableStateOf(Offset.Zero)

    /** 分组前面其他内容的高度，滚出屏幕后沿用 */
    private var leading by mutableIntStateOf(0)

    private val heights by derivedStateOf {
        val spacing = px(GRID_SPACING)
        // 与网格的排布一致，除不尽时行高取较大的
        val tile = (size.width - spacing * (columns + 1) + columns - 1) / columns
        GridHeights(directory ?: ScrollDirectory(emptyList()), columns, tile + spacing, px(SECTION_HEADER_HEIGHT) + spacing)
    }

    private fun px(value: Dp): Int = with(density) { value.roundToPx() }
    private val top: Int get() = px(padding.calculateTopPadding())
    private val bottom: Int get() = px(padding.calculateBottomPadding())

    /** 分组前面其他内容的项数。刷新时目录先到，图片变多的那一刻不能算成负数 */
    private val before: Int get() = (grid.layoutInfo.totalItemsCount - (directory?.size ?: 0)).coerceAtLeast(0)

    /** 一共能滚动的距离 */
    private val range: Long get() = (leading + heights.total + top + bottom - size.height).coerceAtLeast(1)

    /** 已经滚过的距离 */
    private val scrolled: Long
        get() {
            val index = grid.firstVisibleItemIndex - before
            if (index >= 0) return leading + heights.topOf(index) + grid.firstVisibleItemScrollOffset
            val first = grid.layoutInfo.visibleItemsInfo.firstOrNull { it.index == before } ?: return 0
            return leading.toLong() - first.offset.y
        }

    private val fraction: Float get() = ((if (dragging) dragged else scrolled.toDouble()) / range).coerceIn(0.0, 1.0).toFloat()
    private val trackTop: Int get() = top + px(TRACK_GAP)
    private val travel: Int get() = (size.height - trackTop - bottom - px(THUMB_HEIGHT)).coerceAtLeast(1)

    /** 内容超过三屏才出现 */
    val visible: Boolean get() = shown && range > 2L * size.height

    val thumbTop: Float get() = trackTop + fraction * travel

    /** 与把手同一高度的内容，离第一个分组的顶边多远 */
    private val beside: Long get() = (fraction * (leading + heights.total)).toLong() - leading

    val label: String get() = heights.entryAt(beside)?.label.orEmpty() + if (speed < fullSpeed / 2) " · 慢速" else ""

    /** 手指离右边缘的距离（dp） */
    private val away: Float get() = (size.width - finger.x) / density.density
    private val fullSpeed: Double get() = range.toDouble() / travel
    private val speed: Double get() = dragSpeed(fullSpeed, away)

    /** 手指往左移开会盖住气泡，随之抬到手指上方 */
    val bubbleLift: Float
        get() {
            val middle = thumbTop + px(THUMB_HEIGHT) / 2f
            val above = (minOf(middle, finger.y) - px(BUBBLE_LIFT)).coerceAtLeast(trackTop + px(BUBBLE_LIFT) / 3f)
            return minOf(0f, above - middle) * ((away - THUMB_WIDTH.value) / BUBBLE_LIFT.value).coerceIn(0f, 1f)
        }

    /** 轨道刻度：把手到达时的中线与文字。挨得太近的跳过，只有一个时没有意义 */
    val marks: List<Pair<Float, String>> by derivedStateOf {
        val gap = px(MARK_GAP)
        var last = Float.NEGATIVE_INFINITY
        heights.marks.takeIf { it.size > 1 }.orEmpty().mapNotNull { (y, text) ->
            val center = trackTop + (leading + y).toFloat() / (leading + heights.total) * travel + px(THUMB_HEIGHT) / 2f
            (center to text).takeIf { center - last >= gap }?.also { last = center }
        }
    }

    /** 滚动一小段后出现，停下一会儿后隐藏 */
    internal suspend fun watch() = coroutineScope {
        launch { snapshotFlow(::measureLeading).filterNotNull().collect { leading = it } }
        snapshotFlow { grid.isScrollInProgress || dragging }.collectLatest { active ->
            if (!active) {
                delay(HIDE_DELAY_MS)
                shown = false
            } else if (!shown) {
                val from = scrolled
                snapshotFlow { abs(scrolled - from) > px(SHOW_DISTANCE) }.first { it }
                shown = true
            }
        }
    }

    private fun measureLeading(): Int? {
        val items = grid.layoutInfo.visibleItemsInfo
        val top = items.firstOrNull()?.takeIf { it.index == 0 } ?: return null
        return items.firstOrNull { it.index == before }?.let { it.offset.y - top.offset.y }
    }

    /** 比看到的把手大一圈 */
    internal fun touches(position: Offset): Boolean =
        visible && position.x > size.width - px(TOUCH_WIDTH) && position.y - thumbTop in -px(TOUCH_MARGIN).toFloat()..px(THUMB_HEIGHT + TOUCH_MARGIN).toFloat()

    internal fun grab(position: Offset) {
        dragged = scrolled.toDouble()
        finger = position
        dragging = true
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
    }

    /** 手指上下移动了 [step] 像素，离上一次 [elapsed] 毫秒 */
    internal fun dragBy(step: Float, elapsed: Long) {
        val from = dragged.toLong().coerceIn(0, range)
        val mark = markBeside()
        // 放慢后不必先折回拖过头的那一段
        if (speed < fullSpeed) dragged = dragged.coerceIn(0.0, range.toDouble())
        dragged += step * speed
        val to = dragged.toLong().coerceIn(0, range)
        if (to == from) return
        val screensPerSecond = abs(to - from) * 1000f / size.height / elapsed.coerceAtLeast(1)
        skimming = screensPerSecond > if (skimming) SKIM_UNTIL else SKIM_FROM
        if (to < leading) {
            // 负的偏移：第一个标题上方还有这么高的内容
            grid.requestScrollToItem(before, (to - leading).toInt())
        } else {
            val (item, offset) = heights.itemAt(to - leading)
            grid.requestScrollToItem(before + item, offset)
        }
        if (markBeside() != mark) haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
    }

    private fun markBeside(): Int = beside.let { y -> heights.marks.indexOfLast { it.first <= y } }

    /** 手指停住了，加载这里的图片 */
    internal fun rest() {
        skimming = false
    }

    internal fun release() {
        skimming = false
        dragging = false
    }
}

/** [padding] 是网格的内边距，把手在它以内移动 */
@Composable
fun rememberFastScrollState(grid: LazyGridState, directory: ScrollDirectory?, columns: Int, padding: PaddingValues): FastScrollState {
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val currentDirectory = rememberUpdatedState(directory)
    val currentColumns = rememberUpdatedState(columns)
    val currentPadding = rememberUpdatedState(padding)
    return remember(grid, density, haptic) { FastScrollState(grid, density, haptic, currentDirectory, currentColumns, currentPadding) }
}

/**
 * 拖动把手，用在网格外层，先于网格拿到触摸。
 * 一落下就划开的是在滑动网格，仍交给网格；停一下或慢慢移动才算抓住把手
 */
fun Modifier.fastScroll(state: FastScrollState): Modifier = onSizeChanged { state.size = it }.pointerInput(state) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (!state.touches(down.position)) return@awaitEachGesture
        // 只消费按下：不会点开下面的图片，网格仍能接着滑动
        down.consume()
        var position = down.position
        val swiped = withTimeoutOrNull(GRAB_DELAY_MS) {
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull()
                if (change == null || !change.pressed) break
                position = change.position
                if ((position - down.position).getDistance() > viewConfiguration.touchSlop) break
            }
        }
        if (swiped != null) return@awaitEachGesture
        val finger = SteadyFinger(position, GRAB_SLOP.toPx(), REST_SLOP.toPx())
        state.grab(position)
        try {
            var time = down.uptimeMillis
            while (true) {
                val event = withTimeoutOrNull(LOAD_DELAY_MS) { awaitPointerEvent(PointerEventPass.Initial) }
                if (event == null) {
                    state.rest()
                    continue
                }
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                change.consume()
                if (!change.pressed) break
                state.finger = change.position
                val step = finger.moveTo(change.position, change.uptimeMillis)
                if (step == null) state.rest() else state.dragBy(step, change.uptimeMillis - time)
                time = change.uptimeMillis
            }
        } finally {
            state.release()
        }
    }
}

/**
 * 滤掉不是有意的移动：图片多时，一像素就是一百多张。
 * 刚按下要上下移动超过 [slop]、停住后要超过 [restSlop] 才算，并从停住的地方接着走；横着移开时的上下偏移不算
 */
internal class SteadyFinger(private var last: Offset, private var slop: Float, private val restSlop: Float) {
    private var anchor = last.y
    private var movedAt = 0L
    private var resting = true

    /** 手指到了 [position]，返回上下移动了多少，停住时为 null */
    fun moveTo(position: Offset, time: Long): Float? {
        if (!resting && time - movedAt > REST_MS) {
            resting = true
            anchor = last.y
        }
        val (across, along) = position - last
        if (abs(across) > restSlop / 4 && abs(across) > 2 * abs(along)) {
            last = position
            anchor = position.y
            return if (resting) null else 0f
        }
        val moved = position.y - anchor
        val far = abs(moved) > slop
        if (resting && !far) return null
        val step = if (resting) moved - moved.coerceIn(-slop, slop) else along
        if (far) {
            resting = false
            slop = restSlop
            anchor = position.y
            movedAt = time
        }
        last = position
        return step
    }
}

/** 快速滚动条，叠在网格上：滚动时贴着右边缘出现，拖动时显示所在的日期或大小与轨道上的刻度 */
@Composable
fun BoxScope.FastScrollbar(state: FastScrollState) {
    LaunchedEffect(state) { state.watch() }
    AnimatedVisibility(visible = state.dragging, enter = fadeIn(), exit = fadeOut()) {
        Box(Modifier.fillMaxSize()) {
            state.marks.forEach { (center, text) ->
                // 叠在图片上时用浅色底衬托
                Text(
                    text,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset { IntOffset(0, (center - 10.dp.toPx()).roundToInt()) }
                        .padding(end = THUMB_WIDTH + 16.dp)
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.9f), RoundedCornerShape(50))
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
        }
    }
    AnimatedVisibility(
        visible = state.visible,
        enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) + slideInHorizontally(MaterialTheme.motionScheme.defaultEffectsSpec()) { it },
        exit = fadeOut() + slideOutHorizontally { it },
        modifier = Modifier.align(Alignment.TopEnd).offset { IntOffset(0, state.thumbTop.roundToInt()) },
    ) {
        Box(contentAlignment = Alignment.CenterEnd) {
            AnimatedVisibility(
                visible = state.dragging,
                enter = scaleIn(transformOrigin = TransformOrigin(1f, 0.5f)) + fadeIn(),
                exit = scaleOut(transformOrigin = TransformOrigin(1f, 0.5f)) + fadeOut(),
                modifier = Modifier.offset { IntOffset(0, state.bubbleLift.roundToInt()) }.padding(end = THUMB_WIDTH + 16.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    shadowElevation = 3.dp,
                ) {
                    Text(
                        state.label,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                }
            }
            val container by animateColorAsState(
                if (state.dragging) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
                MaterialTheme.motionScheme.fastEffectsSpec(),
                label = "fastScrollThumb",
            )
            val width by animateDpAsState(
                if (state.dragging) THUMB_WIDTH + 8.dp else THUMB_WIDTH,
                MaterialTheme.motionScheme.fastSpatialSpec(),
                label = "fastScrollWidth",
            )
            // 不用 Surface：它会拦下触摸，从把手上划过时网格就收不到了
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    // 按着把手左右晃动时不触发返回手势
                    .systemGestureExclusion()
                    .size(width, THUMB_HEIGHT)
                    .shadow(4.dp, THUMB_SHAPE)
                    .background(container, THUMB_SHAPE)
                    .semantics { contentDescription = "快速滚动" },
            ) {
                Icon(
                    Icons.Outlined.UnfoldMore,
                    contentDescription = null,
                    tint = if (state.dragging) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

private val THUMB_WIDTH = 30.dp
private val THUMB_HEIGHT = 52.dp
private val THUMB_SHAPE = RoundedCornerShape(topStart = THUMB_HEIGHT / 2, bottomStart = THUMB_HEIGHT / 2)

/** 能按到把手的范围：离右边缘的宽度，与上下多出的高度 */
private val TOUCH_WIDTH = 40.dp
private val TOUCH_MARGIN = 4.dp

/** 手指离右边缘超过 [SLOW_FROM] 后逐渐放慢，再移开 [SLOW_SPAN] 时最慢（dp） */
private const val SLOW_FROM = 80f
private const val SLOW_SPAN = 240f

/** 气泡抬到手指上方这么远 */
private val BUBBLE_LIFT = 72.dp

/** 轨道与顶部的间隔 */
private val TRACK_GAP = 6.dp
private val MARK_GAP = 26.dp

/** 滚动这么远才出现，微调位置时不打扰 */
private val SHOW_DISTANCE = 24.dp
private const val HIDE_DELAY_MS = 2_000L

/** 按下后这么久还没划开，算抓住把手 */
private const val GRAB_DELAY_MS = 60L

/** 抓住后移动这么远才开始走，轻点把手时位置不变 */
private val GRAB_SLOP = 4.dp

/** 这么久没有移动超过 [REST_SLOP] 算停住 */
private const val REST_MS = 250L
private val REST_SLOP = 2.dp

/** 手指停下这么久就加载图片 */
private const val LOAD_DELAY_MS = 100L

/** 每秒划过的屏数：超过前者时先不加载图片，低于后者时恢复 */
private const val SKIM_FROM = 12f
private const val SKIM_UNTIL = 4f
