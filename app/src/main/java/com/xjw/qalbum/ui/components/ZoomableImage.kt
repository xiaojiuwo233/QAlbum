package com.xjw.qalbum.ui.components

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.tween
import androidx.compose.animation.splineBasedDecay
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toSize
import coil3.BitmapImage
import coil3.compose.AsyncImage
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.xjw.qalbum.ui.imageloading.LocalImageTileSources
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max

private const val MAX_ZOOM = 5f
private const val DOUBLE_TAP_ZOOM = 2.5f

/** 长图在宽度占满后还能再放大的倍数 */
private const val MAX_ZOOM_OVER_BASE = 3f

/** 长图先整张显示这么久，再放大 */
private const val LONG_IMAGE_PREVIEW_MS = 300L

/** 手势：未确定、平移、交给翻页、双指缩放 */
private enum class Gesture { Undecided, Pan, Released, Transform }

/**
 * 可缩放的图片：双指或双击缩放，放大后拖动平移，拖到边缘后横滑交给翻页。
 *
 * 长图打开后先整张显示，再放大到宽度占满、从顶部开始看；这个大小视为它的 1 倍，[onZoomChanged] 与返回键都以它为准。
 * 图片节点按宽高比放置，共享元素（[imageModifier]）的边界就是图片本身；放大到看不清时叠上分块（[ImageTileLayer]）。
 * 状态按 [stateKey] 记忆，换图后复位。
 */
@Composable
internal fun ZoomableImage(
    model: Any?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    stateKey: Any? = model,
    isActive: Boolean = true,
    resetSignal: Any? = null,
    onTap: (() -> Unit)? = null,
    onZoomChanged: (Float) -> Unit = {},
    /** 图片的宽高比，不知道时按加载出来的图 */
    aspectRatio: Float? = null,
    /** 加在图片节点上，如共享元素 */
    imageModifier: Modifier = Modifier,
    /** 加载完成前显示的缓存小图 */
    placeholderKey: MemoryCache.Key? = null,
    /** 加载完成，附上它的缓存键 */
    onLoaded: (MemoryCache.Key) -> Unit = {},
    /** 打开的转场已结束，长图这时才放大 */
    settled: Boolean = true,
    /** 正在返回：先缩回整张，取消时恢复 */
    leaving: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var scale by remember(stateKey) { mutableFloatStateOf(1f) }
    var offset by remember(stateKey) { mutableStateOf(Offset.Zero) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var nodeSize by remember { mutableStateOf(IntSize.Zero) }
    var imageSize by remember(stateKey) { mutableStateOf(Size.Zero) }
    // 库里没有宽高时先按占位图的
    var placeholderSize by remember(stateKey) { mutableStateOf(Size.Zero) }
    var failed by remember(stateKey) { mutableStateOf(false) }
    // 动图不分块
    var staticImage by remember(stateKey) { mutableStateOf(false) }
    // 每次打开只自动放大一次，用户先动了手也不再放大
    var autoFitDone by remember(stateKey) { mutableStateOf(false) }
    // 返回前的缩放与位置，取消时恢复
    var beforeLeaving by remember(stateKey) { mutableStateOf<Pair<Float, Offset>?>(null) }
    var animation by remember { mutableStateOf<Job?>(null) }
    // 缩放动画的终点，分块按终点准备，不解中途的几档
    var zoomTarget by remember(stateKey) { mutableStateOf<Pair<Float, Offset>?>(null) }
    var fling by remember { mutableStateOf<Job?>(null) }
    val latestOnTap by rememberUpdatedState(onTap)
    val latestOnZoomChanged by rememberUpdatedState(onZoomChanged)
    val latestAspectRatio by rememberUpdatedState(aspectRatio)
    val latestModel by rememberUpdatedState(model)

    fun viewportSize() = Size(viewport.width.toFloat(), viewport.height.toFloat())
    fun ratio(): Float? {
        val loaded = (imageSize.takeIf { it.width > 0f && it.height > 0f } ?: placeholderSize.takeIf { it.width > 0f && it.height > 0f })
            ?.let { it.width / it.height }
        val known = latestAspectRatio?.takeIf { it > 0f && it.isFinite() }
        return when {
            known == null -> loaded
            // 库里的宽高与实际不符时以实际的为准
            loaded != null && abs(loaded - known) > known * 0.02f -> loaded
            else -> known
        }
    }
    // 几何计算只看宽高比
    fun content(): Size = ratio()?.let { Size(it, 1f) } ?: imageSize
    fun isLong() = ImageZoomGeometry.isLong(viewportSize(), content())
    fun base() = ImageZoomGeometry.base(viewportSize(), content())
    fun maxScale() = max(MAX_ZOOM, base() * MAX_ZOOM_OVER_BASE)
    fun clamp(value: Offset, atScale: Float) = ImageZoomGeometry.clamp(value, atScale, viewportSize(), content())

    /** 缩放到 [target]，[toOffset] 给出那时的位置 */
    fun animateZoom(target: Float, durationMs: Int = 220, toOffset: (Float) -> Offset) {
        animation?.cancel()
        fling?.cancel()
        val startScale = scale
        val startOffset = offset
        zoomTarget = target to clamp(toOffset(target), target)
        animation = scope.launch {
            try {
                animate(0f, 1f, animationSpec = tween(durationMs, easing = FastOutSlowInEasing)) { t, _ ->
                    val value = startScale + (target - startScale) * t
                    scale = value
                    offset = clamp(lerp(startOffset, toOffset(target), t), value)
                }
            } finally {
                zoomTarget = null
            }
        }
    }

    /** 长图放大到宽度占满，顶边贴着屏幕 */
    fun fitWidthFromTop() {
        animation?.cancel()
        val start = scale
        val target = base()
        zoomTarget = target to ImageZoomGeometry.topAligned(target, viewportSize(), content())
        animation = scope.launch {
            try {
                animate(start, target, animationSpec = tween(380, easing = FastOutSlowInEasing)) { value, _ ->
                    scale = value
                    offset = ImageZoomGeometry.topAligned(value, viewportSize(), content())
                }
            } finally {
                zoomTarget = null
            }
        }
    }

    // 换图或翻走后回到整张
    LaunchedEffect(stateKey, isActive) {
        animation?.cancel()
        fling?.cancel()
        scale = 1f
        offset = Offset.Zero
        autoFitDone = false
    }
    // 缩回正常大小
    val lastReset = remember { mutableStateOf(resetSignal) }
    LaunchedEffect(resetSignal) {
        if (lastReset.value == resetSignal) return@LaunchedEffect
        lastReset.value = resetSignal
        val target = if (isLong() && autoFitDone) base() else 1f
        val startScale = scale
        val startOffset = offset
        animateZoom(target) { s -> if (s <= 1f) Offset.Zero else startOffset * (s / startScale) }
    }
    LaunchedEffect(stateKey, isActive) {
        // 差一点点就算正好：宽高比换成实际值后会有微小出入
        snapshotFlow { (scale / base()).let { if (abs(it - 1f) < 0.01f) 1f else it } }
            .distinctUntilChanged()
            .collect { latestOnZoomChanged(it) }
    }
    var measured by remember { mutableStateOf(viewport) }
    LaunchedEffect(viewport, imageSize) {
        if (viewport != measured && measured != IntSize.Zero) {
            animation?.cancel()
            fling?.cancel()
            val (nextScale, nextOffset) = ImageZoomGeometry.resized(scale, offset, measured.toSize(), viewportSize(), content())
            scale = nextScale
            offset = nextOffset
        }
        measured = viewport
        offset = clamp(offset, scale)
    }
    val displayed = imageSize != Size.Zero || placeholderSize != Size.Zero
    val long = isLong()
    LaunchedEffect(stateKey, isActive, settled, long, displayed, leaving) {
        if (!isActive || !settled || !long || !displayed || leaving || autoFitDone) return@LaunchedEffect
        delay(LONG_IMAGE_PREVIEW_MS)
        if (autoFitDone || scale != 1f) return@LaunchedEffect
        autoFitDone = true
        fitWidthFromTop()
    }
    LaunchedEffect(leaving) {
        if (leaving) {
            if (scale != 1f) {
                beforeLeaving = scale to offset
                animateZoom(1f, durationMs = 200) { Offset.Zero }
            }
        } else {
            beforeLeaving?.let { (s, o) ->
                beforeLeaving = null
                animateZoom(s) { o }
            }
        }
    }

    // 只给当前页的静态图分块
    val tileSources = LocalImageTileSources.current
    val tiles = remember(stateKey, model, tileSources) {
        tileSources?.let { sources -> ImageTileLayer(scope) { sources.open(latestModel) } }
    }
    DisposableEffect(tiles) { onDispose { tiles?.release() } }
    LaunchedEffect(tiles, isActive, staticImage) {
        val layer = tiles ?: return@LaunchedEffect
        if (!isActive || !staticImage) {
            layer.clear()
            return@LaunchedEffect
        }
        snapshotFlow {
            val (atScale, atOffset) = zoomTarget ?: (scale to offset)
            TileInput(viewportSize(), nodeSize.toSize(), atScale, atOffset, imageSize)
        }.collect { layer.update(it) }
    }

    val ratio = ratio()
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clipToBounds()
            .onSizeChanged { viewport = it }
            .pointerInput(stateKey) {
                detectTapGestures(
                    onTap = { latestOnTap?.invoke() },
                    onDoubleTap = { position ->
                        val base = base()
                        val start = scale
                        // 放大过的回到正常大小，长图整张时放大到宽度占满，其余放大
                        val target = when {
                            start > base * 1.05f -> base
                            start < base * 0.95f -> base
                            else -> base * DOUBLE_TAP_ZOOM
                        }
                        autoFitDone = true
                        val center = Offset(size.width / 2f, size.height / 2f)
                        val focused = ImageZoomGeometry.zoomOffset(offset, position, center, target / start)
                        animateZoom(target) { s -> clamp(focused, s) }
                    },
                )
            }
            .pointerInput(stateKey) {
                val slop = viewConfiguration.touchSlop
                val decay = splineBasedDecay<Offset>(this)
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    fling?.cancel()
                    val velocity = VelocityTracker()
                    var gesture = Gesture.Undecided
                    var drag = Offset.Zero
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.count { it.pressed } >= 2) gesture = Gesture.Transform
                        val pan = event.calculatePan()
                        when (gesture) {
                            Gesture.Transform -> {
                                val centroid = event.calculateCentroid(useCurrent = false)
                                if (!centroid.isSpecified) continue
                                animation?.cancel()
                                autoFitDone = true
                                val next = (scale * event.calculateZoom()).coerceIn(1f, maxScale())
                                val center = Offset(size.width / 2f, size.height / 2f)
                                offset = clamp(
                                    ImageZoomGeometry.zoomOffset(offset, centroid, center, next / scale, pan),
                                    next,
                                )
                                scale = next
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                            // 超过触摸阈值后再判断是平移还是翻页
                            Gesture.Undecided -> if (scale > 1.001f) {
                                drag += pan
                                if (drag.getDistance() > slop) {
                                    val horizontal = abs(drag.x) > abs(drag.y)
                                    gesture = if (horizontal && !ImageZoomGeometry.canPanX(offset, scale, viewportSize(), content(), drag.x)) {
                                        Gesture.Released
                                    } else {
                                        animation?.cancel()
                                        autoFitDone = true
                                        offset = clamp(offset + drag, scale)
                                        event.changes.forEach { if (it.positionChanged()) it.consume() }
                                        Gesture.Pan
                                    }
                                }
                            }
                            Gesture.Pan -> {
                                offset = clamp(offset + pan, scale)
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                            Gesture.Released -> Unit
                        }
                        event.changes.firstOrNull()?.let { velocity.addPosition(it.uptimeMillis, it.position) }
                    } while (event.changes.any { it.pressed })
                    if (gesture == Gesture.Pan) {
                        val speed = velocity.calculateVelocity()
                        // 横向拖不动时只按竖直方向滑
                        val canX = ImageZoomGeometry.maxPan(scale, viewportSize(), content()).x >= 0.5f
                        val initial = Offset(if (canX) speed.x else 0f, speed.y)
                        if (initial.getDistance() > 300f) {
                            fling = scope.launch {
                                AnimationState(Offset.VectorConverter, offset, Offset.VectorConverter.convertToVector(initial))
                                    .animateDecay(decay) {
                                        val clamped = clamp(value, scale)
                                        offset = clamped
                                        if (clamped != value) cancelAnimation()
                                    }
                            }
                        }
                    }
                }
            },
    ) {
        AsyncImage(
            model = ImageRequest.Builder(context).data(model).placeholderMemoryCacheKey(placeholderKey).crossfade(true).build(),
            contentDescription = contentDescription,
            // 转场中边界变形时，Crop 能填满
            contentScale = if (ratio != null) ContentScale.Crop else ContentScale.Fit,
            onLoading = { state -> state.painter?.intrinsicSize?.let { placeholderSize = it } },
            onSuccess = {
                imageSize = it.painter.intrinsicSize
                staticImage = it.result.image is BitmapImage
                failed = false
                it.result.memoryCacheKey?.let(onLoaded)
            },
            onError = { failed = true },
            modifier = (if (ratio != null) Modifier.aspectRatio(ratio) else Modifier.fillMaxSize())
                .then(imageModifier)
                .onSizeChanged { nodeSize = it }
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                }
                .drawWithContent {
                    drawContent()
                    tiles?.draw(this)
                },
        )
        if (failed) Text("图片加载失败", color = Color.White, modifier = Modifier.align(Alignment.Center))
    }
}
