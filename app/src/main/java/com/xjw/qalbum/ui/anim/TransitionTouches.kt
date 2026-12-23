package com.xjw.qalbum.ui.anim

import androidx.compose.animation.AnimatedContentScope
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection

/** AnimatedContent 里的一页，触摸见 [transitionTouches] */
@Composable
internal fun AnimatedContentScope.TransitionPage(page: Any, popped: Boolean, content: @Composable () -> Unit) {
    // 看外层的转场：预测性返回取消后，页面自己的状态会一直停在转场中
    Box(Modifier.transitionTouches(transition.parentTransition ?: transition, page, popped), propagateMinConstraints = true) { content() }
}

/** 离开的页面过这么久就几乎看不见了 */
internal const val LEAVE_GUARD_MS = 120

/** 系统判定双击的时长 */
internal const val OPEN_GUARD_MS = 300

/**
 * 转场 [transition] 期间 [page] 的触摸。动画收尾很长，不能整段禁用，只防误触：
 * - 离开的页面不响应。返回时它盖在上面，淡出后让出触摸，点到的就是看得见的页面；
 * - 刚打开的页面稍等一下，连点两下打开时，第二下不会落在新页面的开关上。
 *
 * [popped] 为已经返回，手势还没松开时不算。
 */
@Composable
private fun Modifier.transitionTouches(transition: Transition<*>, page: Any, popped: Boolean): Modifier {
    var opened by rememberSaveable { mutableStateOf(transition.currentState == page) }
    var faded by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!opened) awaitMotion(OPEN_GUARD_MS)
        opened = true
    }
    LaunchedEffect(popped) {
        faded = false
        if (popped) awaitMotion(LEAVE_GUARD_MS)
        faded = popped
    }
    val leaving = transition.targetState != page
    return when {
        // 触摸只落在图层的裁剪范围内，裁成空的就交给下面的页面
        leaving && faded -> clip(NoShape)
        leaving || !opened -> pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        }
        else -> this
    }
}

/** 按动画的时钟等待，首帧较慢时与转场一起顺延 */
private suspend fun awaitMotion(ms: Int) = animate(0f, 1f, animationSpec = tween(ms)) { _, _ -> }

private val NoShape = object : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density) = Outline.Rectangle(Rect.Zero)
}
