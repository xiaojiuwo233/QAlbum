package com.xjw.qalbum.service.indexer

import com.xjw.qalbum.analytics.Analytics
import com.xjw.qalbum.analytics.elapsedMs
import com.xjw.qalbum.analytics.scanFinished
import com.xjw.qalbum.data.db.StatsCache
import com.xjw.qalbum.data.db.StatsCache.Companion.holding
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.domain.model.ScanProgress
import com.xjw.qalbum.service.work.BackgroundTasks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 扫描调度，全应用共用：同一时间只有一个扫描，进度由各页面共享。
 * 取消后旧任务可能很晚才结束，所以改状态前都要在 [stateLock] 下确认自己仍是 [currentJob]
 */
class ScanController(
    private val settings: SettingsRepository,
    private val pipeline: ScanPipeline,
    private val tasks: BackgroundTasks,
    private val sizeBackfill: ImageSizeBackfill,
    /** 扫描期间暂停统计 */
    private val statsCache: StatsCache? = null,
    private val analytics: Analytics? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _progress = MutableStateFlow<ScanProgress?>(null)
    val progress: StateFlow<ScanProgress?> = _progress.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _automatic = MutableStateFlow(false)

    /** 当前或最近一次扫描是不是后台自动扫描 */
    val automatic: StateFlow<Boolean> = _automatic.asStateFlow()

    /** 保护 [currentJob] 与进度的一致 */
    private val stateLock = Any()

    private var currentJob: Job? = null

    /** 换了访问方式，还没有重新扫描 */
    private var accessSwitched = false

    fun startIncrementalScan() = start(ScanMode.INCREMENTAL)

    fun startFullScan() = start(ScanMode.FULL)

    fun startDeepVerify() = start(ScanMode.DEEP_VERIFY)

    fun onAccessSwitched() {
        accessSwitched = true
    }

    /** 新的访问方式可用后调用：扫描一次，显示之前读不了的图片。返回是否开始了扫描 */
    fun scanAfterSwitch(): Boolean {
        if (!accessSwitched || launch(ScanMode.INCREMENTAL, automatic = false) == null) return false
        accessSwitched = false
        return true
    }

    private fun start(mode: ScanMode) {
        launch(mode, automatic = false)
    }

    /** 后台自动扫描，扫完才返回，与手动扫描共用进度。已有扫描时返回 null；调用方被取消时扫描随之停止 */
    suspend fun runAutomatic(): ScanProgress? {
        val job = launch(ScanMode.INCREMENTAL, automatic = true) ?: return null
        try {
            job.join()
        } catch (ce: CancellationException) {
            job.cancel()
            throw ce
        }
        return synchronized(stateLock) { _progress.value }
    }

    private fun launch(mode: ScanMode, automatic: Boolean): Job? {
        // 在锁内完成判断与登记，避免同时开始两个扫描
        synchronized(stateLock) {
            if (currentJob?.isActive == true) {
                Timber.w("ScanController.start($mode): another scan is running, ignore")
                return null
            }
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val self = coroutineContext[Job]
                val started = System.nanoTime()
                var last: ScanProgress? = null
                try {
                    val root = settings.chatpicPath.first()
                    if (automatic) statsCache.holding {
                        pipeline.scan(root, mode).collect { p ->
                            last = p
                            setProgressIfCurrent(self, p)
                        }
                    } else {
                        // 登记为后台任务，切到后台也继续
                        tasks.track(if (mode == ScanMode.INCREMENTAL) "扫描图片" else "全量扫描图片") { handle ->
                            statsCache.holding {
                                pipeline.scan(root, mode).collect { p ->
                                    last = p
                                    setProgressIfCurrent(self, p)
                                    when (p) {
                                        is ScanProgress.Enumerating -> handle.update("正在比对目录，已发现 ${p.total} 个")
                                        is ScanProgress.Indexing -> handle.update("已扫描 ${p.processed} / ${p.total} 个目录", p.processed.toLong(), p.total.toLong())
                                        else -> Unit
                                    }
                                }
                            }
                        }
                    }
                    // 补读没读到宽高的图
                    sizeBackfill.startIfNeeded()
                } catch (ce: CancellationException) {
                    // 用户取消不算失败
                    last = ScanProgress.Cancelled
                    setProgressIfCurrent(self, ScanProgress.Cancelled)
                    throw ce
                } catch (t: Throwable) {
                    Timber.e(t, "Scan($mode) failed")
                    val failed = ScanProgress.Failed(t.message ?: "未知错误", t.javaClass.simpleName)
                    last = failed
                    setProgressIfCurrent(self, failed)
                } finally {
                    synchronized(stateLock) {
                        if (currentJob === self) {
                            currentJob = null
                            _running.value = false
                        }
                    }
                    analytics?.scanned(mode, automatic, last, elapsedMs(started))
                    if (last is ScanProgress.Done) analytics?.refreshLibrarySize()
                }
            }
            currentJob = job
            _running.value = true
            _automatic.value = automatic
            _progress.value = null
            job.start()
            return job
        }
    }

    /** 请求取消。结束前仍显示正在扫描：调用可能要过一会儿才停，这时不能开始第二个 */
    fun cancel() {
        synchronized(stateLock) { currentJob }?.cancel()
    }

    private fun Analytics.scanned(mode: ScanMode, automatic: Boolean, last: ScanProgress?, durationMs: Long) {
        val (result, reason) = when (last) {
            is ScanProgress.Done -> (if (last.skipped > 0) "partial" else "ok") to null
            is ScanProgress.Failed -> "failed" to last.code
            ScanProgress.Cancelled -> "cancelled" to null
            else -> "failed" to "unfinished"
        }
        val key = when (mode) {
            ScanMode.INCREMENTAL -> "incremental"
            ScanMode.FULL -> "full"
            ScanMode.DEEP_VERIFY -> "verify"
        }
        val done = last as? ScanProgress.Done
        scanFinished(
            key, automatic, result, durationMs, done?.total, reason, done?.skipped?.takeIf { it > 0 }, done?.unreadable?.takeIf { it > 0 },
        )
    }

    /** 自己仍是当前任务时才写进度 */
    private fun setProgressIfCurrent(self: Job?, value: ScanProgress) {
        synchronized(stateLock) {
            if (currentJob === self) _progress.value = value
        }
    }
}
