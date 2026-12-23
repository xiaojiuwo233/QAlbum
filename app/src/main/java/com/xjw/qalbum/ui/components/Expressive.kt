package com.xjw.qalbum.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.ripple
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.xjw.qalbum.ui.anim.rememberFirstShow

// ---- 分段列表：同组各项间隔 2 dp，首尾用大圆角，按下或选中时圆角变形 ----

/** 在分段列表中的位置 */
@Immutable
data class SegmentPosition(val index: Int, val count: Int) {
    val isFirst: Boolean get() = index == 0
    val isLast: Boolean get() = index == count - 1

    companion object {
        val Single = SegmentPosition(0, 1)
    }
}

object SegmentedDefaults {
    val Gap: Dp = 2.dp
    val OuterCorner: Dp = 20.dp
    val InnerCorner: Dp = 4.dp
    val EmphasizedCorner: Dp = 16.dp
}

/** 分段项的外形，圆角随位置、按压与选中变化 */
@Composable
fun animatedSegmentShape(position: SegmentPosition, emphasized: Boolean = false): Shape {
    val spec = MaterialTheme.motionScheme.fastSpatialSpec<Dp>()
    val inner = if (emphasized) SegmentedDefaults.EmphasizedCorner else SegmentedDefaults.InnerCorner
    val top by animateDpAsState(if (position.isFirst) SegmentedDefaults.OuterCorner else inner, spec, label = "segTop")
    val bottom by animateDpAsState(if (position.isLast) SegmentedDefaults.OuterCorner else inner, spec, label = "segBottom")
    // 弹簧回弹可能短暂为负，负圆角会抛异常
    val safeTop = top.coerceAtLeast(0.dp)
    val safeBottom = bottom.coerceAtLeast(0.dp)
    return RoundedCornerShape(topStart = safeTop, topEnd = safeTop, bottomStart = safeBottom, bottomEnd = safeBottom)
}

/** 分段组：按条件添加各项，位置自动计算 */
class SegmentedGroupScope internal constructor() {
    internal val entries = mutableListOf<Pair<Any?, @Composable (SegmentPosition) -> Unit>>()

    fun item(key: Any? = null, content: @Composable (SegmentPosition) -> Unit) {
        entries += key to content
    }
}

@Composable
fun SegmentedGroup(
    modifier: Modifier = Modifier,
    header: String? = null,
    content: SegmentedGroupScope.() -> Unit,
) {
    val scope = SegmentedGroupScope().apply(content)
    val count = scope.entries.size
    Column(modifier = modifier.fillMaxWidth()) {
        if (header != null) SectionHeader(header)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec()),
            verticalArrangement = Arrangement.spacedBy(SegmentedDefaults.Gap),
        ) {
            scope.entries.forEachIndexed { index, (itemKey, item) ->
                key(itemKey ?: index) {
                    val first = rememberFirstShow()
                    val visible = remember { MutableTransitionState(!first).apply { targetState = true } }
                    AnimatedVisibility(
                        visibleState = visible,
                        enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()) +
                            expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()),
                    ) {
                        item(SegmentPosition(index, count))
                    }
                }
            }
        }
    }
}

/** 分段列表项 */
@Composable
fun SegmentedListItem(
    position: SegmentPosition,
    headline: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    selected: Boolean = false,
    leading: (@Composable () -> Unit)? = null,
    supporting: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    interactionSource: MutableInteractionSource? = null,
) {
    val interaction = interactionSource ?: remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val shape = animatedSegmentShape(position, emphasized = pressed || selected)
    val targetColor = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer
    val color by animateColorAsState(targetColor, MaterialTheme.motionScheme.defaultEffectsSpec(), label = "segColor")
    val contentColor = contentColorFor(targetColor).takeIf { it != Color.Unspecified } ?: MaterialTheme.colorScheme.onSurface
    Surface(shape = shape, color = color, contentColor = contentColor, modifier = modifier.fillMaxWidth()) {
        ListItem(
            supportingContent = supporting,
            leadingContent = leading,
            trailingContent = trailing,
            colors = ListItemDefaults.colors(
                containerColor = Color.Transparent,
                contentColor = if (enabled) contentColor else contentColor.copy(alpha = 0.38f),
                leadingContentColor = if (selected) contentColor else MaterialTheme.colorScheme.onSurfaceVariant,
                trailingContentColor = if (selected) contentColor else MaterialTheme.colorScheme.onSurfaceVariant,
                supportingContentColor = if (selected) contentColor.copy(alpha = 0.8f) else MaterialTheme.colorScheme.onSurfaceVariant,
            ),
            modifier = if (onClick != null) {
                Modifier.clickable(
                    interactionSource = interaction,
                    indication = ripple(),
                    enabled = enabled,
                    onClick = onClick,
                )
            } else {
                Modifier
            },
            content = headline,
        )
    }
}

/** 进入二级页的分段项 */
@Composable
fun SegmentedNavigationItem(
    position: SegmentPosition,
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    subtitle: String? = null,
    iconContainerColor: Color = MaterialTheme.colorScheme.secondaryContainer,
    iconContentColor: Color = MaterialTheme.colorScheme.onSecondaryContainer,
) {
    SegmentedListItem(
        position = position,
        modifier = modifier,
        onClick = onClick,
        headline = { Text(title) },
        supporting = subtitle?.let { { Text(it) } },
        leading = icon?.let { { ShapeIcon(it, containerColor = iconContainerColor, contentColor = iconContentColor) } },
        trailing = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null) },
    )
}

/** 开关分段项，整行可点；[leading] 不为空时代替 [icon] */
@Composable
fun SegmentedSwitchItem(
    position: SegmentPosition,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    leading: (@Composable () -> Unit)? = null,
) {
    SegmentedListItem(
        position = position,
        modifier = modifier,
        onClick = { onCheckedChange(!checked) },
        headline = { Text(title) },
        supporting = subtitle?.let { { Text(it) } },
        leading = leading ?: icon?.let { { Icon(it, contentDescription = null) } },
        trailing = {
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                thumbContent = if (checked) {
                    { Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(SwitchDefaults.IconSize)) }
                } else {
                    null
                },
            )
        },
    )
}

/** 放自定义内容的分段容器 */
@Composable
fun SegmentedCard(
    position: SegmentPosition,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    verticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(10.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        shape = animatedSegmentShape(position),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            verticalArrangement = verticalArrangement,
            content = content,
        )
    }
}

// ---- 标题、图标与状态 ----

@Composable
fun SectionHeader(
    text: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 20.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.titleSmallEmphasized,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
        trailing?.invoke()
    }
}

@Composable
fun ShapeIcon(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.secondaryContainer,
    contentColor: Color = MaterialTheme.colorScheme.onSecondaryContainer,
    shape: Shape = CircleShape,
    size: Dp = 40.dp,
    iconSize: Dp = 22.dp,
) {
    Surface(shape = shape, color = containerColor, contentColor = contentColor, modifier = modifier.size(size)) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(iconSize))
        }
    }
}

@Composable
fun BackButton(onClick: () -> Unit) {
    IconButton(onClick = onClick, shapes = IconButtonDefaults.shapes()) {
        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回")
    }
}

@Composable
fun EmptyState(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    message: String? = null,
    action: (@Composable () -> Unit)? = null,
) {
    val first = rememberFirstShow()
    val entrance = remember { Animatable(if (first) 0f else 1f) }
    val spec = MaterialTheme.motionScheme.slowSpatialSpec<Float>()
    LaunchedEffect(Unit) { entrance.animateTo(1f, spec) }
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .widthIn(max = 420.dp)
                .padding(horizontal = 32.dp, vertical = 24.dp)
                .graphicsLayer {
                    val p = entrance.value
                    alpha = p.coerceIn(0f, 1f)
                    scaleX = 0.88f + 0.12f * p
                    scaleY = 0.88f + 0.12f * p
                },
        ) {
            ShapeIcon(
                icon = icon,
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                shape = MaterialShapes.Cookie9Sided.toShape(),
                size = 96.dp,
                iconSize = 40.dp,
            )
            Spacer(Modifier.height(20.dp))
            Text(
                title,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
            if (message != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
            if (action != null) {
                Spacer(Modifier.height(20.dp))
                action()
            }
        }
    }
}

@Composable
fun LoadingState(modifier: Modifier = Modifier, label: String? = null) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            LoadingIndicator(modifier = Modifier.size(56.dp))
            if (label != null) {
                Spacer(Modifier.height(12.dp))
                Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** [fraction] 为 null 时显示不确定进度 */
@Composable
fun WavyProgress(fraction: Float?, modifier: Modifier = Modifier) {
    if (fraction == null) {
        LinearWavyProgressIndicator(modifier = modifier.fillMaxWidth())
    } else {
        val animated by animateFloatAsState(
            targetValue = fraction.coerceIn(0f, 1f),
            animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
            label = "wavyProgress",
        )
        LinearWavyProgressIndicator(
            progress = { animated },
            modifier = modifier.fillMaxWidth(),
        )
    }
}

/** 底部弹窗直接展开到内容高度，不停在半开 */
@Composable
fun rememberFullSheetState(): SheetState = rememberBottomSheetState(
    initialValue = SheetValue.Hidden,
    enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
)

/** 确认框里要处理的数量，还没算出来时先占住一行 */
@Composable
fun AmountLine(amount: String) {
    Text(amount.ifEmpty { " " }, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
}

/** 确认对话框，危险操作的确认按钮用错误色。[amount] 是要处理的数量，突出显示在说明上方 */
@Composable
fun ConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    icon: ImageVector? = null,
    destructive: Boolean = false,
    dismissLabel: String = "取消",
    amount: String? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = icon?.let { { Icon(it, contentDescription = null) } },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                amount?.let { AmountLine(it) }
                Text(text)
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(confirmLabel, color = if (destructive) MaterialTheme.colorScheme.error else Color.Unspecified)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(dismissLabel) } },
    )
}
