@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.xjw.qalbum.ui.anim

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntOffset

/**
 * 页面转场。一级页面之间淡入淡出，进出二级页横向平移，入口展开成整页用 [sharedContainer]，缩略图放大用 [sharedImage]。
 * 规格由调用方从 `MaterialTheme.motionScheme` 取好传入，转场的 lambda 里不能读主题
 */

// ---- 一级页面 ----
private const val FadeInDuration = 220
private const val FadeOutDuration = 90

fun fadeThroughEnter(): EnterTransition =
    fadeIn(tween(FadeInDuration, delayMillis = FadeOutDuration, easing = LinearOutSlowInEasing)) +
        scaleIn(
            initialScale = 0.98f,
            animationSpec = tween(FadeInDuration, delayMillis = FadeOutDuration, easing = LinearOutSlowInEasing),
        )

fun fadeThroughExit(): ExitTransition =
    fadeOut(tween(FadeOutDuration, easing = FastOutLinearInEasing))

// ---- 看图页 ----
fun imageDetailEnter(fadeSpec: FiniteAnimationSpec<Float>, scaleSpec: FiniteAnimationSpec<Float>): EnterTransition =
    fadeIn(fadeSpec) + scaleIn(initialScale = 0.96f, animationSpec = scaleSpec)

fun imageDetailExit(fadeSpec: FiniteAnimationSpec<Float>, scaleSpec: FiniteAnimationSpec<Float>): ExitTransition =
    fadeOut(fadeSpec) + scaleOut(targetScale = 0.96f, animationSpec = scaleSpec)

// ---- 二级页：只移动屏宽的 1/6，配合淡入淡出 ----
private fun axisOffset(fullWidth: Int): Int = fullWidth / 6

fun sharedAxisXEnter(slideSpec: FiniteAnimationSpec<IntOffset>, fadeSpec: FiniteAnimationSpec<Float>): EnterTransition =
    slideInHorizontally(slideSpec) { axisOffset(it) } + fadeIn(fadeSpec)

fun sharedAxisXExit(slideSpec: FiniteAnimationSpec<IntOffset>, fadeSpec: FiniteAnimationSpec<Float>): ExitTransition =
    slideOutHorizontally(slideSpec) { -axisOffset(it) } + fadeOut(fadeSpec)

fun sharedAxisXPopEnter(slideSpec: FiniteAnimationSpec<IntOffset>, fadeSpec: FiniteAnimationSpec<Float>): EnterTransition =
    slideInHorizontally(slideSpec) { -axisOffset(it) } + fadeIn(fadeSpec)

fun sharedAxisXPopExit(slideSpec: FiniteAnimationSpec<IntOffset>, fadeSpec: FiniteAnimationSpec<Float>): ExitTransition =
    slideOutHorizontally(slideSpec) { axisOffset(it) } + fadeOut(fadeSpec)

// ---- 按压反馈 ----

/** 按住时略微缩小，松开回弹；与点击用同一个 [interactionSource] */
@Composable
fun Modifier.pressScale(interactionSource: InteractionSource): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.97f else 1f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "pressScale",
    )
    return graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

// ---- 共享元素 ----

/** 容器变换：入口展开成整页，两边内容各自淡入淡出。没有 scope 时不做动画 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun Modifier.sharedContainer(
    key: String,
    sharedScope: SharedTransitionScope?,
    animatedScope: AnimatedVisibilityScope?,
): Modifier {
    if (sharedScope == null || animatedScope == null) return this
    val boundsSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Rect>()
    return with(sharedScope) {
        this@sharedContainer.sharedBounds(
            sharedContentState = rememberSharedContentState(key = key),
            animatedVisibilityScope = animatedScope,
            boundsTransform = { _, _ -> boundsSpec },
        )
    }
}

/**
 * 返回的转场还没结束就滑动 [list] 时变为 null，入口的 [sharedContainer] 随即撤下，变回列表里的一行；
 * 留着的话，它会慢半拍去追列表，还盖在顶栏上面。转场结束后恢复
 */
@Composable
fun SharedTransitionScope?.untilScrolled(list: ScrollableState, animatedScope: AnimatedVisibilityScope?): SharedTransitionScope? {
    val page = animatedScope?.transition ?: return this
    val nav = page.parentTransition ?: page
    val returning = page.targetState == EnterExitState.Visible && nav.currentState != nav.targetState
    var scrolled by remember(returning) { mutableStateOf(false) }
    if (returning && list.isScrollInProgress) scrolled = true
    return takeUnless { scrolled }
}

/**
 * 共享元素：缩略图与大图之间变形。只画目标页那一份，按 Crop 填满；边界用不回弹的弹簧，落回格子时不会盖到旁边的图。
 * 没有 scope 时不做动画
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun Modifier.sharedImage(
    key: String,
    sharedScope: SharedTransitionScope?,
    animatedScope: AnimatedVisibilityScope?,
): Modifier {
    if (sharedScope == null || animatedScope == null) return this
    val boundsSpec = remember {
        spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow, visibilityThreshold = Rect.VisibilityThreshold)
    }
    return with(sharedScope) {
        this@sharedImage.sharedElement(
            rememberSharedContentState(key = key),
            animatedVisibilityScope = animatedScope,
            boundsTransform = { _, _ -> boundsSpec },
        )
    }
}

/**
 * 转场期间（[active]）把顶栏、底栏画在共享元素上面，飞回的图从栏下面经过。
 * 共享元素层不受页面淡入淡出影响，所以由 [animatedScope] 控制；只在 NavHost 的转场进行中跟随：
 * 预测性返回取消后，页面自己的状态会一直停在转场中，跟着它栏会一直透明
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun Modifier.aboveSharedImages(
    sharedScope: SharedTransitionScope?,
    animatedScope: AnimatedVisibilityScope?,
    active: Boolean,
): Modifier {
    if (sharedScope == null) return this
    val latestActive by rememberUpdatedState(active)
    val overlay = with(sharedScope) {
        this@aboveSharedImages.renderInSharedTransitionScopeOverlay(
            renderInOverlay = { isTransitionActive && latestActive },
            zIndexInOverlay = 1f,
        )
    }
    val navTransition = animatedScope?.transition?.let { it.parentTransition ?: it }
    if (animatedScope == null || navTransition?.currentState == navTransition?.targetState) return overlay
    val fadeSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    return with(animatedScope) { overlay.animateEnterExit(enter = fadeIn(fadeSpec), exit = fadeOut(fadeSpec)) }
}
