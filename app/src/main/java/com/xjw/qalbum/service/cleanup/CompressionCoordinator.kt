package com.xjw.qalbum.service.cleanup

import com.xjw.qalbum.analytics.Analytics
import com.xjw.qalbum.analytics.compressDiscarded
import com.xjw.qalbum.analytics.compressPreview
import com.xjw.qalbum.analytics.compressed
import com.xjw.qalbum.analytics.elapsedMs
import com.xjw.qalbum.analytics.originalsRestored
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.service.cleanup.OriginalCompressor.Prepared
import com.xjw.qalbum.service.cleanup.OriginalCompressor.Preview
import com.xjw.qalbum.service.cleanup.rules.CleanupRunner
import com.xjw.qalbum.service.demo.DemoMode
import com.xjw.qalbum.service.work.BackgroundTasks
import com.xjw.qalbum.ui.common.formatBytes
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 压缩的统一入口。
 *
 * - 开着「压缩后先对比」：先压到缓存（超过 [FULL_LIMIT] 张时只压 [SAMPLE_SIZE] 张样张）显示对比页，确认后才替换原图；
 * - 关闭：直接交给 [CleanupRunner] 在后台压缩。
 */
class CompressionCoordinator(
    private val db: AppDatabase,
    private val compressor: OriginalCompressor,
    private val runner: CleanupRunner,
    private val settings: SettingsRepository,
    private val tasks: BackgroundTasks,
    private val appScope: CoroutineScope,
    private val demo: DemoMode? = null,
    private val analytics: Analytics? = null,
) {
    /** 对比页上的一张：压缩结果或不能压缩的原因，以及是否应用 */
    data class Entry(val preview: Preview, val checked: Boolean) {
        val prepared: Prepared? get() = (preview as? Preview.Ready)?.prepared
    }

    sealed interface Session {
        val quality: Int

        /** 选中的图里能压缩的张数 */
        val eligible: Int

        data class Preparing(override val quality: Int, override val eligible: Int, val done: Int, val total: Int) : Session

        /** [remaining]：只压了样张时，应用后在后台压缩的其余图片 */
        data class Review(
            override val quality: Int, override val eligible: Int, val eligibleBytes: Long, val skipped: Int,
            val entries: List<Entry>, val remaining: List<Long>, val maxSide: Int,
        ) : Session {
            val sampled: Boolean get() = remaining.isNotEmpty()
            val chosen: List<Prepared> get() = entries.filter { it.checked }.mapNotNull { it.prepared }
        }
    }

    private val _session = MutableStateFlow<Session?>(null)
    val session: StateFlow<Session?> = _session.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** 结果提示 */
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    /** 一组对比：样张、其余图片，以及不能压缩的图 */
    private class Plan(
        val targets: List<ImageEntity>,
        val remaining: List<Long>,
        val unavailable: List<Preview.Unavailable>,
        val eligible: Int,
        val eligibleBytes: Long,
        val skipped: Int,
        val maxSide: Int,
    )

    private val lock = Any()
    private var plan: Plan? = null
    private var ruleId: String? = null
    private var job: Job? = null

    /** 正在核对选中的图，选得多时要一会儿 */
    private val starting = AtomicBoolean()

    /** 换质量或结束对比时加一，过期的结果直接丢掉 */
    private var generation = 0

    /** 取消勾选的图，换质量重压后仍然不勾 */
    private var unchecked = emptySet<Long>()

    /** 压缩这些图里能压缩的；[ruleId] 是发起的规则，后台压缩时由那一页显示进度 */
    fun start(ids: Collection<Long>, ruleId: String? = null) {
        if (ids.isEmpty() || demo?.blocks() == true) return
        if (_session.value != null || !starting.compareAndSet(false, true)) {
            _messages.tryEmit("请先完成当前的压缩对比")
            return
        }
        appScope.launch {
            try {
                review(ids, ruleId)
            } finally {
                starting.set(false)
            }
        }
    }

    /** 逐张核对能不能压缩，再压出样张 */
    private suspend fun review(ids: Collection<Long>, ruleId: String?) {
        val dao = db.imageDao()
        val eligible = ArrayList<Long>()
        var eligibleBytes = 0L
        // 张数不多时列出不能压缩的图及原因
        val unavailable = ArrayList<Preview.Unavailable>()
        var skipped = 0
        // 选中的可能有几十万张，逐批判断，不都留在内存里
        for (page in ids.distinct().chunked(SQL_CHUNK)) {
            val rows = dao.getAnyByIds(page).associateBy { it.id }
            for (image in page.mapNotNull(rows::get)) {
                val reason = compressor.unsupportedReason(image)
                if (reason == null) {
                    eligible += image.id
                    eligibleBytes += image.size
                } else if (++skipped <= FULL_LIMIT) {
                    unavailable += Preview.Unavailable(image, reason)
                }
            }
        }
        if (eligible.isEmpty()) {
            _messages.tryEmit(
                unavailable.singleOrNull()?.let { "无法压缩：${it.reason}" }
                    ?: "所选图片均无法压缩，仅支持未压缩过的 JPEG、PNG 原图",
            )
            return
        }
        val quality = settings.compressQuality.first()
        val maxSide = settings.compressMaxSide.first()
        if (!settings.compressCompare.first()) {
            runner.compress(eligible, quality, maxSide, ruleId, from = "direct")
            _messages.tryEmit(if (eligible.size == 1) "正在压缩…" else "正在后台压缩 ${eligible.size} 张")
            return
        }
        compressor.accessError()?.let { error ->
            _messages.tryEmit(error)
            return
        }
        // 张数多时均匀取几张样张
        val chosen = if (eligible.size <= FULL_LIMIT) eligible else List(SAMPLE_SIZE) { eligible[it * eligible.size / SAMPLE_SIZE] }
        val targets = dao.getAnyByIds(chosen).sortedBy { chosen.indexOf(it.id) }
        synchronized(lock) {
            unchecked = emptySet()
            plan = Plan(
                targets = targets,
                remaining = eligible.filterNot(chosen.toSet()::contains),
                unavailable = if (eligible.size + skipped <= FULL_LIMIT) unavailable else emptyList(),
                eligible = eligible.size,
                eligibleBytes = eligibleBytes,
                skipped = skipped,
                maxSide = maxSide,
            )
            this.ruleId = ruleId
        }
        prepare(quality)
    }

    fun setQuality(quality: Int) {
        val current = _session.value ?: return
        if (current.quality == quality) return
        (current as? Session.Review)?.let { review ->
            synchronized(lock) { generation++ }
            compressor.discard(review.entries.mapNotNull { it.prepared })
        }
        prepare(quality)
    }

    fun toggle(imageId: Long) {
        synchronized(lock) {
            val review = _session.value as? Session.Review ?: return
            val entry = review.entries.firstOrNull { it.preview.image.id == imageId && it.prepared != null } ?: return
            unchecked = if (entry.checked) unchecked + imageId else unchecked - imageId
            _session.value = review.copy(entries = review.entries.map { if (it === entry) it.copy(checked = !it.checked) else it })
        }
    }

    /** 应用：勾选的替换原图，样张之外的在后台压缩 */
    fun apply() {
        if (demo?.blocks() == true) return
        val review = synchronized(lock) {
            val current = _session.value as? Session.Review ?: return
            generation++
            plan = null
            _session.value = null
            current
        }
        val chosen = review.chosen
        compressor.discard(review.entries.mapNotNull { it.prepared }.filterNot { it in chosen })
        appScope.launch {
            val started = System.nanoTime()
            val outcome = if (chosen.isEmpty()) {
                OriginalCompressor.Outcome()
            } else {
                tasks.track("应用压缩", cancellable = false) { handle ->
                    compressor.apply(chosen) { n -> handle.update("已替换 $n / ${chosen.size} 张", n.toLong(), chosen.size.toLong()) }
                }
            }
            if (chosen.isNotEmpty()) analytics?.compressed(
                "compare", chosen.size, outcome.compressed, outcome.failed, outcome.skipped, outcome.savedBytes, elapsedMs(started),
                review.quality, review.maxSide, settings.compressKeepOriginal.first(),
            )
            if (review.remaining.isNotEmpty()) runner.compress(review.remaining, review.quality, review.maxSide, ruleId, from = "rest")
            _messages.tryEmit(applyText(outcome, chosen.size, review.remaining.size))
        }
    }

    /** 撤销：丢掉压缩结果，原图不动 */
    fun dismiss() {
        val old = synchronized(lock) {
            generation++
            plan = null
            _session.value.also { _session.value = null }
        }
        job?.cancel()
        (old as? Session.Review)?.let { review -> compressor.discard(review.entries.mapNotNull { it.prepared }) }
        old?.let { analytics?.compressDiscarded(it.eligible, it.quality) }
    }

    fun restoreOriginal(imageId: Long) {
        if (demo?.blocks() == true) return
        appScope.launch {
            val restored = compressor.restore(imageId)
            analytics?.originalsRestored("detail", 1, if (restored) 1 else 0)
            _messages.tryEmit(if (restored) "已还原原图" else "还原失败：文件已变化或无法访问")
        }
    }

    private fun prepare(quality: Int) {
        val (current, gen, skip) = synchronized(lock) {
            val current = plan ?: return
            generation++
            _session.value = Session.Preparing(quality, current.eligible, 0, current.targets.size)
            Triple(current, generation, unchecked)
        }
        job?.cancel()
        job = appScope.launch {
            val started = System.nanoTime()
            val previews = try {
                tasks.track("压缩对比", cancellable = false) {
                    compressor.prepare(current.targets, quality, current.maxSide) { done ->
                        publish(gen, Session.Preparing(quality, current.eligible, done, current.targets.size))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 存储写满或访问断开时收起对比页，不停在「正在压缩」
                Timber.w(e, "Compress: prepare failed")
                synchronized(lock) {
                    if (gen != generation) return@launch
                    plan = null
                    _session.value = null
                }
                _messages.tryEmit("压缩失败，请检查存储空间和文件访问后重试")
                return@launch
            }
            val entries = previews.map { Entry(it, checked = it is Preview.Ready && it.image.id !in skip) } +
                current.unavailable.map { Entry(it, checked = false) }
            val review = Session.Review(quality, current.eligible, current.eligibleBytes, current.skipped, entries, current.remaining, current.maxSide)
            // 期间换了质量或已撤销，这批结果作废
            if (!publish(gen, review)) {
                compressor.discard(entries.mapNotNull { it.prepared })
                return@launch
            }
            val ready = previews.mapNotNull { (it as? Preview.Ready)?.prepared }
            analytics?.compressPreview(
                current.targets.size, ready.size, current.eligible, quality, current.maxSide, elapsedMs(started),
                ready.sumOf { it.image.size }, ready.sumOf { it.savedBytes },
            )
        }
    }

    private fun publish(gen: Int, session: Session): Boolean = synchronized(lock) {
        if (gen != generation) return false
        _session.value = session
        true
    }

    private fun applyText(outcome: OriginalCompressor.Outcome, chosen: Int, remaining: Int): String {
        val parts = ArrayList<String>()
        if (outcome.compressed > 0) parts += "已压缩 ${outcome.compressed} 张，节省 ${formatBytes(outcome.savedBytes)}"
        val missed = chosen - outcome.compressed
        if (missed > 0) parts += "$missed 张因文件变化或无法访问未替换"
        if (remaining > 0) parts += "其余 $remaining 张在后台压缩"
        return parts.joinToString("；").ifEmpty { "未替换任何图片" }
    }

    companion object {
        /** 不超过这么多张时全部压出来对比 */
        const val FULL_LIMIT = 20

        /** 超过时压的样张数 */
        const val SAMPLE_SIZE = 6

        private const val SQL_CHUNK = 500
    }
}
