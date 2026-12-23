package com.xjw.qalbum.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.domain.model.ScanProgress
import com.xjw.qalbum.service.indexer.ScanController
import com.xjw.qalbum.ui.common.formatDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber
import java.util.concurrent.TimeUnit

/** 每 [INTERVAL_HOURS] 小时增量扫描一次。系统常在打开应用时才补上到期的任务，看起来像一打开就扫描 */
class IncrementalScanWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    private val settings: SettingsRepository by inject()
    private val scans: ScanController by inject()

    override suspend fun doWork(): Result {
        if (!settings.autoScan.first()) return Result.success()
        return try {
            // 已有扫描时不再扫描
            val last = scans.runAutomatic() ?: return Result.success()
            Timber.i("IncrementalScanWorker finished with progress=$last")
            settings.setAutoScanLast("${formatDateTime(System.currentTimeMillis())} · ${summary(last)}")
            // 需要用户处理的失败不重试，等下一次
            if (last is ScanProgress.Failed && !last.needsUser) Result.retry() else Result.success()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.e(t, "IncrementalScanWorker failed")
            Result.retry()
        }
    }

    private fun summary(progress: ScanProgress?): String = when (progress) {
        is ScanProgress.Done -> (if (progress.total > 0) "新增或更新 ${progress.total} 张" else "没有新图片") + progress.skippedNote
        is ScanProgress.Failed -> "失败：${progress.reason}"
        ScanProgress.Cancelled -> "已取消"
        else -> "未完成"
    }

    companion object {
        const val NAME_UNIQUE = "qalbum_incremental_scan"

        private const val INTERVAL_HOURS = 6L

        /** 开启时排程，关闭时取消，可重复调用 */
        fun schedule(context: Context, enabled: Boolean) {
            val work = WorkManager.getInstance(context)
            if (!enabled) {
                work.cancelUniqueWork(NAME_UNIQUE)
                return
            }
            // 第一次也等一个周期，不在开启后马上扫描
            val request = PeriodicWorkRequestBuilder<IncrementalScanWorker>(INTERVAL_HOURS, TimeUnit.HOURS)
                .setInitialDelay(INTERVAL_HOURS, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .build()
            work.enqueueUniquePeriodicWork(NAME_UNIQUE, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
