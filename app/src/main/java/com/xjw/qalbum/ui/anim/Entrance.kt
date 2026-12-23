package com.xjw.qalbum.ui.anim

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val ShownSaver = Saver<Boolean, Boolean>(save = { false }, restore = { it })

/** 首次显示为 true；返回或切换页面后恢复出来的为 false，不重播入场动画 */
@Composable
fun rememberFirstShow(): Boolean = rememberSaveable(saver = ShownSaver) { true }

/** 首屏卡片依次上浮并淡入，[index] 决定先后。只在首次显示时播放，占位大小不变 */
@Composable
fun StaggeredEntrance(
    index: Int,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val first = rememberFirstShow()
    val offset = remember { Animatable(if (first) 1f else 0f) }
    val alpha = remember { Animatable(if (first) 0f else 1f) }
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val distance = with(LocalDensity.current) { 24.dp.toPx() }
    if (first) LaunchedEffect(Unit) {
        delay(index.coerceAtMost(10) * 45L)
        launch { offset.animateTo(0f, spatial) }
        alpha.animateTo(1f, effects)
    }
    Box(
        modifier = modifier.graphicsLayer {
            this.alpha = alpha.value
            translationY = offset.value * distance
        },
    ) { content() }
}
