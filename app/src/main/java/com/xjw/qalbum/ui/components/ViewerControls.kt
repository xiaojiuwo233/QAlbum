package com.xjw.qalbum.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.xjw.qalbum.ui.common.formatTitleDate
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

// 看图与看视频共用的手势与浮层

/** 深色半透明，在任何图片上都看得清 */
internal val ViewerChromeColor = Color(0xFF1E1F22).copy(alpha = 0.82f)

/** 浮层显隐与竖向手势：单击切换浮层，上滑打开详情，下滑关闭。横向拖动留给翻页 */
@Stable
internal class ViewerState {
    private var chromeVisible by mutableStateOf(true)
    var detailsVisible by mutableStateOf(false)

    var zoom by mutableFloatStateOf(1f)

    /** 改变后复位缩放（见 [ZoomableImage]） */
    var zoomReset by mutableIntStateOf(0)
        private set

    /** 正在按时间定位，准备好后关闭 */
    var locating by mutableStateOf(false)
        private set

    private var dragging by mutableStateOf(false)
    private var dragged by mutableFloatStateOf(0f)
    private val springBack = Animatable(0f)

    /** 图片下移的距离。逐帧变化，只在绘制时读取，拖动时不重组 */
    val offset: Float get() = if (dragging) dragged else springBack.value

    private val resting by derivedStateOf { offset < 1f }

    /** 下滑途中隐藏，弹回后再显示 */
    val chromeShown: Boolean get() = chromeVisible && resting

    fun toggleChrome() {
        chromeVisible = !chromeVisible
        if (!chromeVisible) detailsVisible = false
    }

    fun showDetails() {
        chromeVisible = true
        detailsVisible = true
    }

    /** 开始定位，详情与其他浮层一起收起 */
    fun locate() {
        locating = true
        chromeVisible = false
        detailsVisible = false
    }

    /** 返回键先收起详情、复位缩放 */
    val handlesBack: Boolean get() = detailsVisible || zoom > 1f

    fun back() {
        if (detailsVisible) detailsVisible = false else zoomReset++
    }

    /** 下滑的进度（0–1），决定缩小与变淡的程度 */
    fun progress(density: Density): Float = with(density) { offset / 400.dp.toPx() }.coerceIn(0f, 1f)

    suspend fun PointerInputScope.detectDrags(onClose: () -> Unit) = coroutineScope {
        val velocity = VelocityTracker()
        var decided = false
        fun settleBack() {
            launch {
                springBack.snapTo(dragged)
                dragging = false
                springBack.animateTo(0f, spring(stiffness = Spring.StiffnessMedium))
            }
            chromeVisible = true
        }
        detectVerticalDragGestures(
            onDragStart = {
                decided = false
                dragging = false
                dragged = 0f
                velocity.resetTracking()
            },
            onDragEnd = {
                if (dragging) {
                    val speed = runCatching { velocity.calculateVelocity().y }.getOrDefault(0f)
                    // 关闭时图片停在松手的位置
                    if (dragged > 120.dp.toPx() || (dragged > 0f && speed > 600.dp.toPx())) onClose() else settleBack()
                }
            },
            onDragCancel = { if (dragging) settleBack() },
        ) { change, amount ->
            if (!decided) {
                decided = true
                dragging = !detailsVisible && zoom <= 1.05f && amount > 0f
            }
            if (dragging) {
                // 往回拖也要消费，拖回原位松手不会误关闭
                change.consume()
                chromeVisible = false
                velocity.addPosition(change.uptimeMillis, change.position)
                dragged = (dragged + amount).coerceAtLeast(0f)
            } else if (zoom <= 1.01f && amount < -8f && !detailsVisible) {
                change.consume()
                showDetails()
            } else if (amount > 8f && detailsVisible) {
                change.consume()
                detailsVisible = false
            }
        }
    }
}

/** 竖向手势，背景随下滑变淡 */
internal fun Modifier.viewerGestures(viewer: ViewerState, onClose: () -> Unit): Modifier = this
    .drawBehind { drawRect(Color.Black.copy(alpha = 1f - viewer.progress(this) * 0.7f)) }
    .pointerInput(viewer) { with(viewer) { detectDrags(onClose) } }

/** 跟着下滑移动的部分 */
internal fun Modifier.viewerLayer(viewer: ViewerState): Modifier = graphicsLayer {
    val progress = viewer.progress(this)
    translationY = viewer.offset
    scaleX = 1f - progress * 0.15f
    scaleY = scaleX
    alpha = 1f - progress * 0.2f
    val radius = progress * 24.dp.toPx()
    shape = RoundedCornerShape(radius)
    clip = radius > 0f
}

/** 顶栏：返回、时间与说明、右侧按钮 */
@Composable
internal fun ViewerTopBar(
    time: Long,
    info: String,
    onBack: () -> Unit,
    backIcon: ImageVector = Icons.Outlined.Close,
    backLabel: String = "关闭",
    actions: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.7f), Color.Transparent)))
            // 横屏时还要避开侧边的导航栏与挖孔
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(start = 4.dp, top = 6.dp, end = 4.dp, bottom = 28.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ViewerIconButton(backIcon, backLabel, onBack)
        Column(modifier = Modifier.weight(1f).padding(start = 4.dp)) {
            Text(
                formatTitleDate(time),
                style = MaterialTheme.typography.titleMedium,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                info,
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.72f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        actions()
    }
}

@Composable
internal fun ViewerIconButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    IconButton(onClick = onClick, shapes = IconButtonDefaults.shapes()) {
        Icon(icon, contentDescription = label, tint = Color.White)
    }
}

/** 图片很多时定位要等一会儿，过后才显示 */
@Composable
internal fun BoxScope.LocatingIndicator(viewer: ViewerState) {
    AnimatedVisibility(viewer.locating, Modifier.align(Alignment.Center), enter = fadeIn(tween(delayMillis = 400))) {
        ContainedLoadingIndicator(containerColor = ViewerChromeColor, indicatorColor = Color.White)
    }
}

/** 底部的操作栏 */
@Composable
internal fun ViewerActionBar(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = ViewerChromeColor,
            contentColor = Color.White,
            modifier = Modifier.widthIn(max = 520.dp),
        ) {
            Box(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) { content() }
        }
    }
}

@Composable
internal fun PreviewAction(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val color = if (enabled) Color.White else Color.White.copy(alpha = 0.4f)
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(MaterialTheme.shapes.large)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp),
    ) {
        Icon(icon, contentDescription = label, tint = color)
        Spacer(Modifier.height(2.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = color)
    }
}
