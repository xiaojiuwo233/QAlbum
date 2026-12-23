package com.xjw.qalbum.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.xjw.qalbum.data.db.dao.QqScopeIds
import com.xjw.qalbum.service.cleanup.PictureDeleteFacts
import com.xjw.qalbum.service.cleanup.PictureDeleteOptions
import com.xjw.qalbum.service.cleanup.QuarantineManager
import com.xjw.qalbum.ui.common.formatBytes
import org.koin.compose.koinInject

/**
 * 删除图片的确认：默认移入回收站，也可永久删除。
 * 有其他版本、或其他聊天也在用时才显示相应选项，数字来自 [QuarantineManager.deleteFacts]。[includeArchived]：
 * 归档页里归档的图也可删除
 */
@Composable
fun DeleteImagesDialog(
    imageIds: Collection<Long>,
    onDismiss: () -> Unit,
    onTrash: (PictureDeleteOptions) -> Unit,
    onPermanent: (PictureDeleteOptions) -> Unit,
    sourceScope: QqScopeIds? = null,
    initialOptions: PictureDeleteOptions = PictureDeleteOptions(),
    noun: String = "图片",
    includeArchived: Boolean = false,
) {
    val manager = koinInject<QuarantineManager>()
    val facts by produceState<PictureDeleteFacts?>(null, imageIds, sourceScope, includeArchived) {
        value = manager.deleteFacts(imageIds, sourceScope, includeArchived)
    }
    var chosen by remember(imageIds) { mutableStateOf(initialOptions.copy(includeArchived = includeArchived)) }
    val count = imageIds.size
    val current = facts
    // 没有显示「其他版本」一项时，只删选中的
    val options = if (current?.withVersions == 0) chosen.copy(linkedVersions = false) else chosen
    val ready = current != null && current.accessError == null && current.removable(options) > 0
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.Delete, contentDescription = null) },
        title = { Text(if (count == 1) "删除这张$noun？" else "删除 $count 张$noun？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    buildString {
                        if (current != null) append(formatBytes(current.bytes(options))).append(" · ")
                        append(if (includeArchived) "可从回收站恢复，恢复后仍为归档" else "可从回收站恢复")
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (current != null && current.withVersions > 0) {
                    OptionRow(
                        checked = options.linkedVersions,
                        label = "连同原图、缩略图等其他版本",
                        onChange = { chosen = chosen.copy(linkedVersions = it) },
                    )
                }
                if (current != null && current.shared > 0) {
                    OptionRow(
                        checked = options.includeShared,
                        label = if (count == 1) "包含其他聊天共用的图片" else "包含其他聊天共用的 ${current.shared} 张",
                        onChange = { chosen = chosen.copy(includeShared = it) },
                    )
                }
                val hint = when {
                    current == null -> null
                    current.accessError != null -> current.accessError
                    current.protectedCount >= count -> if (count == 1) "已归档，不会删除" else "均已归档，不会删除"
                    current.protectedCount > 0 -> "已归档的 ${current.protectedCount} 张不会删除"
                    else -> null
                }
                if (hint != null) {
                    Text(
                        hint,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (hint == current?.accessError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = { onTrash(options) }, enabled = ready) { Text("移入回收站") } },
        dismissButton = {
            Row {
                TextButton(
                    onClick = { onPermanent(options) },
                    enabled = ready,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("永久删除") }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        },
    )
}

/** 弹窗里的勾选项 */
@Composable
internal fun OptionRow(checked: Boolean, label: String, onChange: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = onChange),
    ) {
        Checkbox(checked = checked, onCheckedChange = null, modifier = Modifier.padding(12.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}
