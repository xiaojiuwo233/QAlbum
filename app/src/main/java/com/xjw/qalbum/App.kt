package com.xjw.qalbum

import android.app.Application
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import coil3.ImageLoader
import coil3.SingletonImageLoader
import com.xjw.qalbum.analytics.Analytics
import com.xjw.qalbum.analytics.createAnalyticsBackend
import com.xjw.qalbum.data.db.DatabaseOpener
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.di.appModule
import com.xjw.qalbum.log.AppLog
import com.xjw.qalbum.log.CrashHandler
import com.xjw.qalbum.log.FileLoggingTree
import com.xjw.qalbum.log.LogcatCapture
import com.xjw.qalbum.service.cleanup.ArchiveManager
import com.xjw.qalbum.service.cleanup.OriginalCompressor
import com.xjw.qalbum.service.cleanup.QuarantineManager
import com.xjw.qalbum.worker.IncrementalScanWorker
import com.xjw.qalbum.worker.QqSourceRefreshWorker
import com.xjw.qalbum.worker.QuarantinePurgeWorker
import com.xjw.qalbum.worker.ScheduledCleanupWorker
import com.xjw.qalbum.service.work.TaskForegroundService
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import org.koin.android.ext.android.get
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.androidx.workmanager.koin.workManagerFactory
import org.koin.core.context.startKoin
import org.koin.core.logger.Level
import org.koin.dsl.module
import timber.log.Timber

class App : Application() {

    override fun onCreate() {
        super.onCreate()

        // 应用数据的挂载隔离会被 su 进程继承，不加这个参数即使是 root 也看不到 QQ 的私有目录；
        // 必须在第一次使用 Root 前设置
        Shell.setDefaultBuilder(Shell.Builder.create().setFlags(Shell.FLAG_MOUNT_MASTER))

        // 新的预取方式按行号保留可见区旁边的行，列表一变就可能在屏幕外多留几百个格子
        @OptIn(ExperimentalFoundationApi::class)
        ComposeFoundationFlags.isPreferDefaultCacheWindowOverPrefetchStrategyLazyGrid = false

        // 日志要最早初始化，才能记录之后的一切。LogcatCapture 只在 release 启动，不与 Timber 的输出重复
        AppLog.init(this)
        // 统计与崩溃日志：release 为 Firebase，debug 只写日志
        val analyticsBackend = createAnalyticsBackend(this)
        CrashHandler.install(forUpload = analyticsBackend::forCrashReport)
        Timber.plant(FileLoggingTree())
        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        } else {
            LogcatCapture.start()
        }
        Timber.i(
            "===== App 启动 v%s (build %d) %s =====",
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE,
            if (BuildConfig.DEBUG) "debug" else "release",
        )

        startKoin {
            androidLogger(if (BuildConfig.DEBUG) Level.INFO else Level.ERROR)
            androidContext(this@App)
            workManagerFactory()
            modules(appModule, module { single { analyticsBackend } })
        }

        // 带异常的 error 日志作为非致命错误上传
        val analytics = get<Analytics>()
        analytics.start()
        Timber.plant(analytics.errorTree())
        get<CoroutineScope>().launch { get<SettingsRepository>().detailedLog.collect(AppLog::setDetailed) }

        // 需要升级数据库时立即打开，其余启动工作排队等它
        get<DatabaseOpener>().upgradeIfNeeded()

        // 在新的扫描与清理之前，处理上次没完成的文件操作
        val quarantineManager = get<QuarantineManager>()
        val compressor = get<OriginalCompressor>()
        get<CoroutineScope>().launch {
            quarantineManager.reconcilePending()
            runCatching { compressor.reconcile() }.onFailure { Timber.w(it, "Compress reconcile failed") }
        }
        // 后台任务通知的渠道
        TaskForegroundService.createChannel(this)
        // 让归档图的显示状态与设置一致
        get<ArchiveManager>().start()

        // ---- 后台任务，重复排程不受影响 ----
        // 每天清理到期的回收站与原图备份
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            QuarantinePurgeWorker.NAME_UNIQUE,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<QuarantinePurgeWorker>(
                QuarantinePurgeWorker.INTERVAL_HOURS,
                TimeUnit.HOURS,
            ).build(),
        )

        // 每周清理，选了规则才排程
        val settings = get<SettingsRepository>()
        // 自动扫描，每 6 小时一次增量；完成引导前还没有授权，先不排程
        get<CoroutineScope>().launch {
            combine(settings.autoScan, settings.onboardingDone) { enabled, ready -> enabled && ready }
                .distinctUntilChanged()
                .collect { enabled -> IncrementalScanWorker.schedule(this@App, enabled) }
        }
        get<CoroutineScope>().launch {
            var before: Set<String>? = null
            settings.scheduledCleanupRules.distinctUntilChanged().collect { rules ->
                val added = before?.let { (rules - it).isNotEmpty() } == true
                before = rules
                ScheduledCleanupWorker.schedule(this@App, rules.isNotEmpty(), restart = added)
            }
        }
        // 每天充电时读取聊天来源里的新消息
        get<CoroutineScope>().launch {
            settings.qqAutoRefresh.distinctUntilChanged().collect { enabled -> QqSourceRefreshWorker.schedule(this@App, enabled) }
        }

        // AsyncImage 用这个图片加载器，才能读取 QQ 的缓存
        SingletonImageLoader.setSafe { get<ImageLoader>() }
    }
}
