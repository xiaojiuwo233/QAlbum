package com.xjw.qalbum.ui.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.xjw.qalbum.access.DirectFileAccess
import com.xjw.qalbum.domain.model.AccessMode
import com.xjw.qalbum.ui.common.openUrl
import com.xjw.qalbum.ui.components.SegmentPosition
import com.xjw.qalbum.ui.components.SegmentedGroup
import com.xjw.qalbum.ui.components.MarkdownText
import com.xjw.qalbum.ui.components.SegmentedGroupScope
import com.xjw.qalbum.ui.components.SegmentedSwitchItem
import kotlinx.coroutines.delay
import org.koin.androidx.compose.koinViewModel

/** 文件访问：选择方式并显示状态与下一步，从其他应用回来时重新检测。Root 方式下可以开启高级功能 */
@Composable
fun AccessSettingsScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = koinViewModel(),
    sharedScope: SharedTransitionScope? = null,
    animatedScope: AnimatedVisibilityScope? = null,
) {
    val mode by viewModel.accessMode.collectAsState()
    val access by viewModel.access.collectAsState()
    val path by viewModel.chatpicPath.collectAsState()
    val advanced by viewModel.advancedFeatures.collectAsState()
    val acknowledged by viewModel.advancedRiskAcknowledged.collectAsState()
    var confirmAdvanced by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val requestDirect = rememberDirectRequest(viewModel)
    LaunchedEffect(mode) { viewModel.checkAccess(mode) }
    LifecycleResumeEffect(Unit) {
        viewModel.checkAccess()
        onPauseOrDispose { }
    }

    SettingsPageScaffold(
        SettingsCategory.ACCESS, onBack, sharedScope, animatedScope,
        actions = {
            IconButton(onClick = { viewModel.checkAccess(showProgress = true) }, shapes = IconButtonDefaults.shapes()) {
                Icon(Icons.Outlined.Refresh, contentDescription = "重新检测")
            }
        },
    ) { notify ->
        LaunchedEffect(Unit) { viewModel.switchScan.collect { notify("已切换访问方式，正在扫描图片") } }
        SegmentedGroup(header = "访问方式") {
            accessModeItems(mode, viewModel::switchAccessMode, rootSubtitle = "可开启高级功能，按群聊和发送人整理图片")
        }
        SegmentedGroup(header = "状态") {
            accessStatusItems(
                state = access?.takeIf { it.mode == mode },
                path = path,
                onRetry = { viewModel.checkAccess(showProgress = true) },
                onRequestShizuku = viewModel::requestShizuku,
                onOpenShizuku = { openShizuku(context) },
                onInstallShizuku = { openUrl(context, SHIZUKU_SITE) },
                onRequestDirect = requestDirect,
            )
        }
        if (mode == AccessMode.SHIZUKU) SettingsNote("设备重启后，需在 Shizuku 中重新启动服务。")
        // 只能在 Root 下开启；切到 Shizuku 后仍显示，以便关闭
        if (mode == AccessMode.ROOT || advanced) {
            SegmentedGroup(header = "高级功能") {
                item("advanced") { position ->
                    SegmentedSwitchItem(
                        position = position,
                        icon = Icons.Outlined.Forum,
                        title = "高级功能",
                        subtitle = "读取 QQ 聊天记录，按群聊和发送人整理、清理图片",
                        checked = advanced,
                        onCheckedChange = { on ->
                            when {
                                !on -> viewModel.setAdvancedFeatures(false)
                                acknowledged == true -> viewModel.setAdvancedFeatures(true)
                                acknowledged == false -> confirmAdvanced = true
                            }
                        },
                    )
                }
            }
        }
    }
    if (confirmAdvanced) {
        AdvancedRiskDialog(
            onConfirm = {
                confirmAdvanced = false
                viewModel.enableAdvancedFeatures()
            },
            onDismiss = {
                confirmAdvanced = false
                viewModel.cancelAdvancedFeatures()
            },
        )
    }
}

/** 第一次开启高级功能前的风险提示 */
private val ADVANCED_RISK = """
    高级功能会在 Root 权限下复制、读取并解密 QQ 的本地数据库，用于按群聊、私聊和发送人整理图片。开启前，请您知悉：

    - 数据库的读取与解密方法来源于互联网公开资料，并非腾讯公司提供或授权，本应用与腾讯公司不存在任何关联。
    - **该操作可能违反《腾讯 QQ 软件许可及服务协议》，存在账号被限制或封禁等风险。**
    - QQ 版本更新可能导致相关功能失效或结果不准确。
    - 本功能仅供学习与研究使用，**因使用本功能产生的一切后果由您自行承担。**
""".trimIndent()

/** 风险提示至少要看这么久 */
private const val ADVANCED_WAIT_SECONDS = 10

@Composable
private fun AdvancedRiskDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    var remaining by rememberSaveable { mutableIntStateOf(ADVANCED_WAIT_SECONDS) }
    LaunchedEffect(remaining) {
        if (remaining > 0) {
            delay(1_000)
            remaining--
        }
    }
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.WarningAmber, contentDescription = null) },
        title = { Text("开启高级功能前请注意") },
        text = {
            MarkdownText(ADVANCED_RISK, onOpenUrl = { openUrl(context, it) }, modifier = Modifier.verticalScroll(rememberScrollState()))
        },
        confirmButton = {
            Button(onClick = onConfirm, enabled = remaining == 0, shapes = ButtonDefaults.shapes()) {
                // 两种文字占同样的宽度，倒数结束时按钮不移动
                Box(contentAlignment = Alignment.Center) {
                    Text("我已了解风险，开启", modifier = Modifier.alpha(if (remaining > 0) 0f else 1f))
                    if (remaining > 0) Text("请阅读（$remaining 秒）")
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

internal val AccessMode.label: String
    get() = when (this) {
        AccessMode.ROOT -> "Root"
        AccessMode.SHIZUKU -> "Shizuku"
        AccessMode.DIRECT -> "直接访问"
    }

/** 三种访问方式，设置页与首次引导共用 */
internal fun SegmentedGroupScope.accessModeItems(
    selected: AccessMode, onSelect: (AccessMode) -> Unit, rootSubtitle: String, recommended: AccessMode? = null,
) {
    val subtitles = listOf(
        AccessMode.ROOT to rootSubtitle,
        AccessMode.SHIZUKU to "无需 Root，授权后即可使用",
        AccessMode.DIRECT to "由系统直接授权，仅适用于部分旧版 Android",
    )
    for ((mode, subtitle) in subtitles) item(mode.name) { position ->
        RadioOptionItem(
            position = position,
            selected = selected == mode,
            title = if (mode == recommended) "${mode.label} · 推荐" else mode.label,
            subtitle = subtitle,
            onClick = { onSelect(mode) },
        )
    }
}

/** 申请直接访问：Android 10 及以下请求存储权限，Android 11 起打开系统的目录选择页 */
@Composable
internal fun rememberDirectRequest(viewModel: SettingsViewModel): () -> Unit {
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), viewModel::onStoragePermission)
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree(), viewModel::onFolderPicked)
    return {
        if (DirectFileAccess.BY_PATH) {
            permission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            // 个别系统去掉了目录选择页
            runCatching { folder.launch(viewModel.directFolder()) }.onFailure { viewModel.onFolderPicked(null) }
        }
    }
}

/** 访问方式的状态，设置页与首次引导共用 */
internal fun SegmentedGroupScope.accessStatusItems(
    state: AccessState?,
    path: String,
    onRetry: () -> Unit,
    onRequestShizuku: () -> Unit,
    onOpenShizuku: () -> Unit,
    onInstallShizuku: () -> Unit,
    onRequestDirect: () -> Unit,
) {
    if (state == null || state.checking) {
        item("checking") { position -> StatusItem(position, StatusTone.BUSY, "正在检测…") }
        return
    }
    val shizuku = state.shizuku
    when {
        shizuku?.state == ShizukuState.NotInstalled -> item("permission") { position ->
            StatusItem(position, StatusTone.ERROR, "未安装 Shizuku", "安装并启动服务后，返回授权", "下载", onInstallShizuku)
        }
        shizuku?.state == ShizukuState.NotRunning -> item("permission") { position ->
            StatusItem(position, StatusTone.WARNING, "Shizuku 未运行", "请在 Shizuku 中通过无线调试或 Root 启动服务", "打开", onOpenShizuku)
        }
        shizuku?.state == ShizukuState.PermissionDenied -> item("permission") { position ->
            StatusItem(position, StatusTone.WARNING, "未授权", "允许 QAlbum 使用 Shizuku", "授权", onRequestShizuku)
        }
        state.granted == false -> item("permission") { position ->
            when (state.mode) {
                AccessMode.ROOT -> StatusItem(
                    position, StatusTone.ERROR, "未获得 Root 权限", "请在 Magisk、KernelSU 等 Root 管理器中允许 QAlbum", "重试", onRetry,
                )
                AccessMode.SHIZUKU -> StatusItem(position, StatusTone.ERROR, "无法连接 Shizuku", "请在 Shizuku 中重新启动服务后重试", "重试", onRetry)
                AccessMode.DIRECT -> DirectRequestItem(position, state.directIssue, onRequestDirect)
            }
        }
        else -> item("permission") { position ->
            StatusItem(
                position, StatusTone.GOOD,
                when (state.mode) {
                    AccessMode.ROOT -> "已获得 Root 权限"
                    AccessMode.SHIZUKU -> "已授权 Shizuku"
                    AccessMode.DIRECT -> "已授权直接访问"
                },
            )
        }
    }
    if (state.granted == true) {
        item("folder") { position: SegmentPosition ->
            when {
                state.folderFound != true -> StatusItem(position, StatusTone.WARNING, "未找到 QQ 图片目录", "请确认已安装 QQ，或在「扫描」中修改目录")
                state.folderReadable == true -> StatusItem(position, StatusTone.GOOD, "可以读取 QQ 图片目录", shortPath(path))
                else -> StatusItem(
                    position, StatusTone.ERROR, "无权读取图片目录",
                    when (state.mode) {
                        AccessMode.ROOT -> "请检查目录权限与路径"
                        AccessMode.SHIZUKU -> "高版本 Android 或新版 QQ 可能禁止 Shizuku 访问该目录，请改用 Root"
                        AccessMode.DIRECT -> "当前系统或 QQ 版本禁止直接访问该目录，请改用 Root"
                    },
                )
            }
        }
    }
}

@Composable
private fun DirectRequestItem(position: SegmentPosition, issue: DirectIssue?, onRequest: () -> Unit) {
    val context = LocalContext.current
    when {
        issue == DirectIssue.WRONG_FOLDER ->
            StatusItem(position, StatusTone.ERROR, "所选目录不正确", "请勿切换目录，直接点按「使用此文件夹」", "重试", onRequest)
        DirectFileAccess.BY_PATH ->
            if (issue == null) StatusItem(position, StatusTone.WARNING, "未授权", "允许 QAlbum 访问存储空间", "授权", onRequest)
            else StatusItem(position, StatusTone.ERROR, "未授权", "存储权限已被拒绝，请在系统设置中允许", "设置") { openAppSettings(context) }
        issue == null ->
            StatusItem(position, StatusTone.WARNING, "未授权", "请在打开的页面中点按「使用此文件夹」", "授权", onRequest)
        else ->
            StatusItem(position, StatusTone.ERROR, "未授权", "如系统提示无法使用此文件夹，则不支持直接访问，请改用 Root", "重试", onRequest)
    }
}

private fun openAppSettings(context: Context) {
    runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))) }
}

/** 长路径只留最后几段 */
internal fun shortPath(path: String): String {
    val parts = path.trimEnd('/').split('/')
    return if (parts.size <= 4) path else "…/" + parts.takeLast(3).joinToString("/")
}
