package com.xjw.qalbum.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Deselect
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.xjw.qalbum.ui.common.formatCountExact
import com.xjw.qalbum.ui.gallery.GridLocator

/** 平时与多选的顶栏之间淡入淡出 */
@Composable
fun TopBarCrossfade(selecting: Boolean, modifier: Modifier = Modifier, content: @Composable (selecting: Boolean) -> Unit) {
    val enter = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val exit = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    AnimatedContent(
        targetState = selecting,
        modifier = modifier,
        transitionSpec = { fadeIn(enter) togetherWith fadeOut(exit) },
        label = "topBar",
    ) { content(it) }
}

/** 多选顶栏里的全选，已全选时改为取消 */
@Composable
fun SelectAllButton(all: Boolean, onSelectAll: () -> Unit, onClear: () -> Unit) {
    IconButton(onClick = if (all) onClear else onSelectAll, shapes = IconButtonDefaults.shapes()) {
        Icon(if (all) Icons.Outlined.Deselect else Icons.Outlined.SelectAll, contentDescription = if (all) "取消全选" else "全选")
    }
}

/** 多选时的顶栏 */
@Composable
fun SelectionTopBar(
    count: Int,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    unit: String = "张",
    actions: @Composable RowScope.() -> Unit = {},
) {
    TopAppBar(
        modifier = modifier,
        title = {
            AnimatedContent(
                targetState = count,
                transitionSpec = {
                    val up = targetState > initialState
                    (slideInVertically { if (up) it else -it } + fadeIn()) togetherWith
                        (slideOutVertically { if (up) -it else it } + fadeOut())
                },
                label = "selectionCount",
            ) { value -> Text("已选 ${formatCountExact(value)} $unit") }
        },
        subtitle = { if (subtitle != null) Text(subtitle) },
        navigationIcon = {
            IconButton(onClick = onClose, shapes = IconButtonDefaults.shapes()) {
                Icon(Icons.Outlined.Close, contentDescription = "取消选择")
            }
        },
        actions = actions,
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
    )
}

/** 底部居中的浮动工具栏 */
@Composable
fun FloatingActionToolbar(
    visible: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = slideInVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) { it / 2 } +
            scaleIn(spatial, initialScale = 0.85f) + fadeIn(effects),
        exit = slideOutVertically(MaterialTheme.motionScheme.fastSpatialSpec()) { it / 2 } +
            scaleOut(MaterialTheme.motionScheme.fastSpatialSpec(), targetScale = 0.85f) + fadeOut(effects),
    ) {
        HorizontalFloatingToolbar(
            expanded = true,
            colors = FloatingToolbarDefaults.vibrantFloatingToolbarColors(),
            modifier = Modifier
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
            content = content,
        )
    }
}

/** 按时间定位后显示，回到原来的排序与位置 */
@Composable
fun ReturnToolbar(locator: GridLocator, enabled: Boolean, modifier: Modifier = Modifier) {
    val canReturn by locator.canReturn.collectAsState()
    FloatingActionToolbar(visible = enabled && canReturn, modifier = modifier) {
        ToolbarIconAction(Icons.Outlined.Close, "关闭", onClick = locator::stay)
        ToolbarPrimaryAction(Icons.AutoMirrored.Outlined.Undo, "返回原排序", onClick = locator::goBack)
    }
}

/** 图标操作，长按显示文字 */
@Composable
fun ToolbarIconAction(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        IconButton(onClick = onClick, enabled = enabled, shapes = IconButtonDefaults.shapes()) {
            Icon(icon, contentDescription = label)
        }
    }
}

/** 主操作 */
@Composable
fun ToolbarPrimaryAction(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    containerColor: Color = MaterialTheme.colorScheme.primary,
    contentColor: Color = MaterialTheme.colorScheme.onPrimary,
) {
    Spacer(Modifier.width(4.dp))
    Button(
        onClick = onClick,
        enabled = enabled,
        shapes = ButtonDefaults.shapes(),
        colors = ButtonDefaults.buttonColors(containerColor = containerColor, contentColor = contentColor),
        contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(label)
    }
}
