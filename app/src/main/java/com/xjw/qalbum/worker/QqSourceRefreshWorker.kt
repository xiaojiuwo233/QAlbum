package com.xjw.qalbum.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.domain.model.AccessMode
import com.xjw.qalbum.qq.QqSourceRepository
import kotlinx.coroutines.flow.first
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber
import java.util.concurrent.TimeUnit

/** 每天充电时读取聊天来源里的新消息。只在 Root 方式、开启高级功能并手动读取过一次之后执行，失败时第二天再试 */
class QqSourceRefreshWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    private val settings: SettingsRepository by inject()
    private val sources: QqSourceRepository by inject()

    override suspend fun doWork(): Result {
        if (settings.accessMode.first() != AccessMode.ROOT || !settings.advancedFeatures.first() || !settings.qqAutoRefresh.first()) {
            return Result.success()
        }
        if (sources.dao.markedAccounts() == 0) return Result.success()
        return try {
            sources.refreshAndWait()
            Timber.i("QqSourceRefreshWorker: %s", sources.report.value ?: "")
            Result.success()
        } catch (t: Throwable) {
            Timber.e(t, "QqSourceRefreshWorker failed")
            Result.success()
        }
    }

    companion object {
        const val NAME_UNIQUE = "qalbum_qq_source_refresh"

        /** 开启时排程，关闭时取消 */
        fun schedule(context: Context, enabled: Boolean) {
            val work = WorkManager.getInstance(context)
            if (!enabled) {
                work.cancelUniqueWork(NAME_UNIQUE)
                return
            }
            val request = PeriodicWorkRequestBuilder<QqSourceRefreshWorker>(1, TimeUnit.DAYS)
                .setConstraints(Constraints.Builder().setRequiresCharging(true).setRequiresBatteryNotLow(true).build())
                .build()
            work.enqueueUniquePeriodicWork(NAME_UNIQUE, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
