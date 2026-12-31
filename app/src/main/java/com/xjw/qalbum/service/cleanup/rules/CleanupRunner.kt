package com.xjw.qalbum.service.cleanup.rules

import com.xjw.qalbum.analytics.Analytics
import com.xjw.qalbum.analytics.compressed
import com.xjw.qalbum.analytics.deleted
import com.xjw.qalbum.analytics.elapsedMs
import com.xjw.qalbum.data.db.StatsCache
import com.xjw.qalbum.data.db.StatsCache.Companion.holding
import com.xjw.qalbum.service.cleanup.OriginalCompressor
import com.xjw.qalbum.service.cleanup.PictureDeleteOptions
import com.xjw.qalbum.service.cleanup.PictureDeleteResult
import com.xjw.qalbum.service.cleanup.QuarantineManager
import com.xjw.qalbum.service.cleanup.SkipReason
import com.xjw.qalbum.service.cleanup.failure
import com.xjw.qalbum.service.cleanup.merge
import com.xjw.qalbum.service.work.BackgroundTasks
import com.xjw.qalbum.ui.common.formatBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

/** 批量处理选中的图片，在应用范围里执行并登记为后台任务，离开页面也继续。一次一个，后来的排队 */
class CleanupRunner(
    private val quarantine: QuarantineManager,
    private val compressor: OriginalCompressor,
    private val tasks: BackgroundTasks,
    private val appScope: CoroutineScope,
    /** 执行期间暂停统计 */
    private val statsCache: StatsCache? = null,
    private val analytics: Analytics? = null,
) {
    /** 正在执行的任务；[ruleId] 是发起的规则，其他入口为 null */
    data class Running(val ruleId: String?, val title: String, val done: Int, val total: Int)

    private val _running = MutableStateFlow<Running?>(null)
    val running: StateFlow<Running?> = _running.asStateFlow()

    private val _results = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** 执行结果 */
    val results: SharedFlow<String> = _results.asSharedFlow()

    private val queue = Mutex()

    @Volatile
    private var current: Job? = null

    /** 移入回收站；[linkedVersions] 为真时连同其他版本 */
    fun trash(ids: Collection<Long>, title: String, linkedVersions: Boolean, ruleId: String? = null): Job? {
        val options = PictureDeleteOptions(linkedVersions = linkedVersions, includeShared = true, sameMessage = false)
        return enqueue(ruleId, "清理：$title", RuleAction.TRASH, ids.toList(), { totals, result, ms ->
            analytics?.deleted("rule", false, ids.size, totals.done, totals.skipped, totals.failed, totals.trash.bytes, ms, ruleId, result)
        }) { page, _ -> trashStep(page, options, title) }
    }

    /** 直接压缩并替换；[from] 供统计用：direct 没开对比，rest 是对比后的其余图片 */
    fun compress(ids: Collection<Long>, quality: Int, maxSide: Int, ruleId: String? = null, from: String = "direct") {
        enqueue(ruleId, "压缩原图", RuleAction.COMPRESS, ids.toList(), { totals, result, ms ->
            analytics?.compressed(from, ids.size, totals.done, totals.failed, totals.skipped, totals.saved, ms, quality, maxSide, null, result)
        }) { page, progress ->
            val outcome = compressor.compress(page, quality, maxSide, progress)
            Step(done = outcome.compressed, saved = outcome.savedBytes, skipped = outcome.skipped, failed = outcome.failed, problems = outcome.problems)
        }
    }

    private suspend fun trashStep(page: List<Long>, options: PictureDeleteOptions, title: String): Step {
        val result = quarantine.quarantinePictures(page, options, title)
        return Step(done = result.selectedProcessed, skipped = result.skippedCount, failed = result.partial, trash = result)
    }

    /** 定时清理用：排在前面的任务之后执行，返回处理完的部分。另起一个协程，用户停止它时不会连定时任务一起取消 */
    suspend fun trashNow(ids: List<Long>, title: String, linkedVersions: Boolean): PictureDeleteResult {
        if (ids.isEmpty()) return PictureDeleteResult()
        val options = PictureDeleteOptions(linkedVersions = linkedVersions, includeShared = true, sameMessage = false)
        return queue.withLock {
            val totals = Totals()
            coroutineScope {
                val task = launch {
                    current = currentCoroutineContext()[Job]
                    run(null, "定时清理：$title", RuleAction.TRASH, ids, announce = false, totals = totals) { page, _ -> trashStep(page, options, title) }
                }
                task.join()
                current = null
                totals.trash.copy(stopped = task.isCancelled)
            }
        }
    }

    /** 停止当前任务，排队的照常进行 */
    fun cancel() {
        current?.cancel()
    }

    /** 一批的结果，[trash] 是移入回收站的明细，[problems] 是压缩失败的原因 */
    private class Step(
        val done: Int, val saved: Long = 0, val skipped: Int = 0, val failed: Int = 0, val trash: PictureDeleteResult = PictureDeleteResult(),
        val problems: Map<SkipReason, Int> = emptyMap(),
    )

    /** 整个任务的累计 */
    private class Totals {
        var done = 0
        var saved = 0L
        var skipped = 0
        var failed = 0
        var trash = PictureDeleteResult()
        var problems = emptyMap<SkipReason, Int>()

        fun add(step: Step) {
            done += step.done
            saved += step.saved
            skipped += step.skipped
            failed += step.failed
            trash += step.trash
            problems = problems.merge(step.problems)
        }
    }

    private fun enqueue(
        ruleId: String?,
        title: String,
        action: RuleAction,
        ids: List<Long>,
        finished: (Totals, String, Long) -> Unit,
        process: suspend (page: List<Long>, progress: (Int) -> Unit) -> Step,
    ): Job? {
        if (ids.isEmpty()) return null
        val queuedAt = System.currentTimeMillis()
        return appScope.launch {
            queue.withLock {
                val waited = System.currentTimeMillis() - queuedAt
                if (waited > 1_000) Timber.i("CleanupRunner: %s waited %d ms for the previous task", title, waited)
                current = currentCoroutineContext()[Job]
                try {
                    run(ruleId, title, action, ids, finished = finished, process = process)
                } finally {
                    current = null
                }
            }
        }
    }

    /** 执行一个任务，结果累计到 [totals]；[announce] 为假时不提示结果，没轮到的记进结果 */
    private suspend fun run(
        ruleId: String?,
        title: String,
        action: RuleAction,
        ids: List<Long>,
        announce: Boolean = true,
        totals: Totals = Totals(),
        finished: ((Totals, String, Long) -> Unit)? = null,
        process: suspend (page: List<Long>, progress: (Int) -> Unit) -> Step,
    ) = statsCache.holding { tasks.track(title) { handle ->
        val total = ids.size
        var processed = 0
        val started = System.nanoTime()
        var result = "ok"
        fun report(position: Int) {
            _running.value = Running(ruleId, title, position, total)
            handle.update(detail = progressText(action, position, total), done = position.toLong(), total = total.toLong())
        }
        report(0)
        try {
            for (page in ids.chunked(if (action == RuleAction.COMPRESS) 1 else PAGE)) {
                currentCoroutineContext().ensureActive()
                // 没有文件访问就停下，不把整批记成「未处理」
                quarantine.fileAccessError()?.let { error ->
                    if (announce) _results.tryEmit(if (processed == 0) error else resultText(action, totals, stopped = true) + "；$error")
                    else totals.trash += PictureDeleteResult.skipped(SkipReason.DISCONNECTED, total - processed)
                    result = "no_access"
                    return@track
                }
                val base = processed
                // 停止时先做完手上这批，已处理的都算进结果
                val step = withContext(NonCancellable) { process(page) { n -> report(base + n) } }
                totals.add(step)
                processed = base + page.size
                report(processed)
            }
            if (announce) _results.tryEmit(resultText(action, totals, stopped = false))
        } catch (e: CancellationException) {
            result = "cancelled"
            if (announce) _results.tryEmit(resultText(action, totals, stopped = true))
            throw e
        } catch (e: Exception) {
            result = "failed"
            Timber.e(e, "CleanupRunner: $title failed")
            if (announce) _results.tryEmit("${title}未完成：${e.message ?: e.javaClass.simpleName}")
            else totals.trash += PictureDeleteResult.skipped(SkipReason.FAILED, total - processed)
        } finally {
            _running.value = null
            finished?.invoke(totals, result, elapsedMs(started))
        }
    } }

    private fun progressText(action: RuleAction, done: Int, total: Int): String {
        val verb = if (action == RuleAction.COMPRESS) "已压缩" else "已处理"
        return "$verb $done / $total 张"
    }

    private fun resultText(action: RuleAction, totals: Totals, stopped: Boolean): String =
        (if (stopped) "已停止，" else "") + when (action) {
            RuleAction.TRASH -> totals.trash.message()
            RuleAction.COMPRESS -> listOfNotNull(
                "已压缩 ${totals.done} 张，节省 ${formatBytes(totals.saved)}",
                "${totals.skipped} 张无需压缩".takeIf { totals.skipped > 0 },
                totals.problems.failure("压缩"),
            ).joinToString("；")
        }

    private companion object {
        const val PAGE = 200
    }
}
