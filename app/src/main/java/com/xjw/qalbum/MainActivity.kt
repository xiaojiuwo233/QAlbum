package com.xjw.qalbum

import android.Manifest
import android.app.UiModeManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.domain.model.ThemeMode
import com.xjw.qalbum.service.demo.DemoMode
import com.xjw.qalbum.service.work.BackgroundTasks
import com.xjw.qalbum.ui.common.LocalDemoMode
import com.xjw.qalbum.ui.components.DatabaseUpgradeDialog
import com.xjw.qalbum.ui.compress.CompressionHost
import com.xjw.qalbum.ui.imageloading.FdFastPath
import com.xjw.qalbum.ui.imageloading.ImageTileSources
import com.xjw.qalbum.ui.imageloading.LocalImageTileSources
import com.xjw.qalbum.ui.navigation.AppNavigation
import com.xjw.qalbum.ui.theme.QAlbumTheme
import com.xjw.qalbum.ui.update.UpdateDialogHost
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject

class MainActivity : ComponentActivity() {

    private val settings: SettingsRepository by inject()
    private val tasks: BackgroundTasks by inject()
    private val tileSources: ImageTileSources by inject()
    private val imageAccess: FdFastPath by inject()
    private val demo: DemoMode by inject()

    // 拒绝时任务照常执行，只是没有进度通知
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        // 内容延伸到状态栏与导航栏后面
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.Transparent.value.toInt(), Color.Transparent.value.toInt()),
            navigationBarStyle = SystemBarStyle.auto(Color.Transparent.value.toInt(), Color.Transparent.value.toInt()),
        )
        super.onCreate(savedInstanceState)

        setContent {
            // 读到外观设置后再显示，避免先闪一下浅色
            val theme by settings.themeSettings.collectAsState(initial = null)
            val demoOn by demo.enabled.collectAsState()
            QAlbumTheme(theme ?: return@setContent) {
                CompositionLocalProvider(LocalImageTileSources provides tileSources, LocalDemoMode provides demoOn) {
                    Surface(modifier = Modifier.fillMaxSize()) {
                        AppNavigation()
                    }
                    // 各页面共用的弹窗与对比页
                    DatabaseUpgradeDialog()
                    CompressionHost()
                    UpdateDialogHost()
                }
            }
        }
        lifecycleScope.launch { imageAccess.warmUp() }
        askNotificationPermissionOnFirstTask()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) followThemeMode()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                demo.blocked.collect { Toast.makeText(this@MainActivity, "演示模式下不可用", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    /** 把固定的深浅色告诉系统，下次启动的启动屏颜色才正确。清单里已声明自行处理 uiMode，切换时页面不重建 */
    @RequiresApi(Build.VERSION_CODES.S)
    private fun followThemeMode() {
        val uiMode = getSystemService(UiModeManager::class.java) ?: return
        lifecycleScope.launch {
            settings.themeSettings.map { it.mode }.distinctUntilChanged().collect { mode ->
                uiMode.setApplicationNightMode(
                    when (mode) {
                        ThemeMode.SYSTEM -> UiModeManager.MODE_NIGHT_AUTO
                        ThemeMode.LIGHT -> UiModeManager.MODE_NIGHT_NO
                        ThemeMode.DARK -> UiModeManager.MODE_NIGHT_YES
                    },
                )
            }
        }
    }

    /** 第一次有后台任务时请求通知权限（Android 13 起） */
    private fun askNotificationPermissionOnFirstTask() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (granted() || settings.notificationPermissionAsked.first()) return@repeatOnLifecycle
                tasks.tasks.first { it.isNotEmpty() }
                if (granted() || settings.notificationPermissionAsked.first()) return@repeatOnLifecycle
                settings.setNotificationPermissionAsked()
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun granted() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
}
