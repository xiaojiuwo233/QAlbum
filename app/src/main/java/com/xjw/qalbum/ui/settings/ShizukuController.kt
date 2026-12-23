package com.xjw.qalbum.ui.settings

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku

/** Shizuku 的状态：没安装、没启动、没授权、已授权 */
enum class ShizukuState { NotInstalled, NotRunning, PermissionDenied, Granted }

data class ShizukuStatus(val state: ShizukuState)

fun probeShizuku(context: Context): ShizukuStatus {
    // 没安装时 pingBinder 也只返回 false，要先查应用是否存在，才能提示去安装
    val installed = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
    }.isSuccess
    if (!installed) return ShizukuStatus(ShizukuState.NotInstalled)
    return try {
        if (!Shizuku.pingBinder()) {
            ShizukuStatus(ShizukuState.NotRunning)
        } else {
            val granted = Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            ShizukuStatus(if (granted) ShizukuState.Granted else ShizukuState.PermissionDenied)
        }
    } catch (t: Throwable) {
        // 已安装但调用出错，按没启动处理
        ShizukuStatus(ShizukuState.NotRunning)
    }
}

/** 结果由 [Shizuku.OnRequestPermissionResultListener] 回调 */
fun requestShizukuPermission() {
    try {
        if (Shizuku.isPreV11()) {
            // 旧版不支持
            return
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Shizuku.requestPermission(REQ_CODE)
        }
    } catch (_: Throwable) {
        // 服务没启动时可能抛异常
    }
}

internal fun openShizuku(context: Context) {
    val intent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE) ?: return
    runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

private const val REQ_CODE = 0x51AB1

internal const val SHIZUKU_SITE = "https://shizuku.rikka.app/"

/** 与 AndroidManifest 的 <queries> 一致 */
private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
