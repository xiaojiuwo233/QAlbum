package com.xjw.qalbum.ui.cleanup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xjw.qalbum.access.ChatFeatures
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.dao.CleanupDao
import com.xjw.qalbum.data.db.dao.ImageDao
import com.xjw.qalbum.data.db.dao.RuleStats
import com.xjw.qalbum.data.preferences.LastRuleStats
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.data.db.StatsCache
import com.xjw.qalbum.service.cleanup.ArchiveManager
import com.xjw.qalbum.service.demo.DemoMode
import com.xjw.qalbum.service.cleanup.rules.CleanupRule
import com.xjw.qalbum.service.cleanup.rules.CleanupRunner
import com.xjw.qalbum.service.cleanup.rules.RuleScope
import com.xjw.qalbum.service.cleanup.rules.RuleSql
import com.xjw.qalbum.service.cleanup.rules.SqlPart
import com.xjw.qalbum.data.paging.calmDuringBulkWrites
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import timber.log.Timber
import java.time.LocalDate
import java.time.Year
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

/** 回收站批量操作的状态，页面重建后仍要保留，由清理页根部显示 */
internal object CleanupOpState {
    private val busyCount = AtomicInteger(0)

    val busy = MutableStateFlow(false)
    val purgeProgress = MutableStateFlow<PurgeProgress?>(null)
    val message = MutableStateFlow<String?>(null)

    fun pushBusy() {
        busy.value = busyCount.incrementAndGet() > 0
    }

    fun popBusy() {
        busy.value = busyCount.decrementAndGet() > 0
    }
}

/** 各版本的占用 */
data class StorageOverview(
    val originals: ImageDao.SourceBreakdownRow?,
    val previews: ImageDao.SourceBreakdownRow?,
    val others: ImageDao.SourceBreakdownRow?,
    val thumbs: ImageDao.ThumbnailTrashSummary,
) {
    val totalBytes: Long get() = (originals?.bytes ?: 0) + (previews?.bytes ?: 0) + (others?.bytes ?: 0) + thumbs.bytes
}

/** 清理页上的一条规则；[stats] 为 null 时正在统计 */
data class RuleCard(val rule: CleanupRule, val option: Int, val stats: RuleStats?)

/** 是否读取过来源，以及最近一次完整读取的时间（0 为没有过） */
data class SourcesState(val read: Boolean = false, val completeReadAt: Long = 0)

data class MonthBucket(val year: Int, val month: Int, val count: Int, val bytes: Long, val from: Long, val until: Long) {
    val label: String get() = "$year 年 $month 月"
}

/** 清理页与按时间清理共用 */
class CleanupViewModel(
    private val db: AppDatabase,
    private val runner: CleanupRunner,
    private val archive: ArchiveManager,
    private val settings: SettingsRepository,
    private val statsCache: StatsCache,
    private val lastStats: LastRuleStats,
    chatFeatures: ChatFeatures,
) : ViewModel() {

    private val ruleDao = db.cleanupRuleDao()
    private val imageDao = db.imageDao()

    // ---- 概览 ----

    val storage: StateFlow<StorageOverview?> = combine(
        statsCache.observe("source-breakdown") { imageDao.sourceBreakdown() },
        statsCache.observe("thumbnail-summary") { imageDao.thumbnailTrashSummary() },
    ) { rows, thumbs ->
        StorageOverview(
            originals = rows.firstOrNull { it.source == "chatraw" },
            previews = rows.firstOrNull { it.source == "chatimg" },
            others = rows.filter { it.source != "chatraw" && it.source != "chatimg" }
                .takeIf { it.isNotEmpty() }
                ?.let { list -> ImageDao.SourceBreakdownRow("other", list.sumOf { it.count }, list.sumOf { it.bytes }) },
            thumbs = thumbs,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val archivedCount: StateFlow<Int> = archive.pageStatuses
        .flatMapLatest { statuses -> statsCache.observe("archive-count:$statuses") { imageDao.archiveCount(statuses) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /** 是否显示「按聊天」一组 */
    val chatAvailable: StateFlow<Boolean> = chatFeatures.available
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    // ---- 规则 ----

    val rules: StateFlow<List<RuleCard>> = combine(CleanupRule.listed.map(::cardFlow)) { it.toList() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CleanupRule.listed.map { RuleCard(it, it.defaultOption, null) })

    /** 没读取过来源时都是 0 */
    val chatRules: StateFlow<List<RuleCard>> = combine(CleanupRule.chat.map(::cardFlow)) { it.toList() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CleanupRule.chat.map { RuleCard(it, it.defaultOption, null) })

    val sources: StateFlow<SourcesState> = combine(
        db.qqSourceDao().observeAccounts(),
        db.qqSourceDao().observeCompleteReadAt(),
    ) { accounts, completeReadAt -> SourcesState(accounts.isNotEmpty(), completeReadAt) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SourcesState())

    private fun cardFlow(rule: CleanupRule): Flow<RuleCard> =
        settings.cleanupRuleParam(rule.id)
            .map { it?.takeIf { value -> rule.option(value) != null } ?: rule.defaultOption }
            .distinctUntilChanged()
            .flatMapLatest { option ->
                val part = rule.where(option, CleanupRule.today())
                val key = ruleStatsKey(part, rule.scope)
                statsCache.observe(key) { ruleDao.stats(RuleSql.stats(part, rule.scope)) }
                    .onEach { lastStats[rule.id, option] = it }
                    .map<RuleStats, RuleCard> { RuleCard(rule, option, it) }
                    // 这次打开还没算过时先显示上次的，从没算过为「统计中」
                    .onStart { if (!statsCache.has(key)) emit(RuleCard(rule, option, lastStats[rule.id, option])) }
            }

    val running: StateFlow<CleanupRunner.Running?> = runner.running

    fun cancelRunning() = runner.cancel()

    /** 估算节省用 */
    val compressQuality: StateFlow<Int> = settings.compressQuality
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsRepository.DEFAULT_COMPRESS_QUALITY)

    // ---- 按时间清理 ----

    /** 由每天的数据合成月份，新的在前 */
    val months: StateFlow<List<MonthBucket>?> =
        statsCache.observe("days:" + SqlPart(CleanupRule.PICTURE)) { ruleDao.days(RuleSql.days(SqlPart(CleanupRule.PICTURE), RuleScope.PICTURE)) }
            .map { rows ->
                val zone = ZoneId.systemDefault()
                rows.filter { it.bucketKey > 1000 }.groupBy { row ->
                    // date_bucket = 年 × 1000 + 当年第几天
                    val year = (row.bucketKey / 1000).toInt()
                    val day = (row.bucketKey % 1000).toInt().coerceIn(1, Year.of(year).length())
                    year to LocalDate.ofYearDay(year, day).monthValue
                }.map { (key, list) ->
                    val (year, month) = key
                    val start = LocalDate.of(year, month, 1)
                    MonthBucket(
                        year = year, month = month,
                        count = list.sumOf { it.count }, bytes = list.sumOf { it.bytes },
                        from = start.atStartOfDay(zone).toInstant().toEpochMilli(),
                        until = start.plusMonths(1).atStartOfDay(zone).toInstant().toEpochMilli(),
                    )
                }.sortedWith(compareByDescending<MonthBucket> { it.year }.thenByDescending { it.month })
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // ---- 回收站入口 ----

    val quarantineStats: StateFlow<CleanupDao.QuarantineStatsRow> = db.cleanupDao().observeQuarantineStats().calmDuringBulkWrites()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CleanupDao.QuarantineStatsRow(0, 0))

    val backupStats: StateFlow<CleanupDao.QuarantineStatsRow> = db.originalBackupDao().observeStats().calmDuringBulkWrites()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CleanupDao.QuarantineStatsRow(0, 0))

    /** 不包含收到的文件时只算聊天视频 */
    val videoStats: StateFlow<CleanupDao.QuarantineStatsRow> = combine(db.videoDao().observeSources(), settings.videoIncludeFiles) { rows, include ->
        rows.filter { include || it.source == com.xjw.qalbum.data.db.entity.VideoEntity.SOURCE_CHAT }
    }
        .map { rows -> CleanupDao.QuarantineStatsRow(rows.sumOf { it.count }, rows.sumOf { it.bytes }) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CleanupDao.QuarantineStatsRow(0, 0))

    /** 没有进行中的操作时为 null */
    val purgeProgress: StateFlow<PurgeProgress?> = CleanupOpState.purgeProgress.asStateFlow()

    /** 操作结果，显示后调用 [consumeMessage] */
    val message: StateFlow<String?> = CleanupOpState.message.asStateFlow()

    fun consumeMessage() {
        CleanupOpState.message.value = null
    }
}

data class PurgeProgress(val done: Int, val total: Int, val label: String = "正在清理…")

/** 在应用范围里执行，离开页面也继续；异常转成提示。演示模式下不执行并返回 false */
internal fun CoroutineScope.launchCleanupOp(label: String, demo: DemoMode, block: suspend CoroutineScope.() -> Unit): Boolean {
    if (demo.blocks()) return false
    launchCleanupOp(label, block)
    return true
}

private fun CoroutineScope.launchCleanupOp(label: String, block: suspend CoroutineScope.() -> Unit) = launch {
    CleanupOpState.pushBusy()
    try {
        block()
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Timber.e(t, "%s 失败", label)
        CleanupOpState.message.value = "$label 失败：${t.message ?: t.javaClass.simpleName}"
    } finally {
        CleanupOpState.popBusy()
    }
}

/** 每 [periodMs] 最多更新一次，首个值立即发出 */
internal fun <T> Flow<T>.throttle(periodMs: Long = 1_500L): Flow<T> = transform { value ->
    emit(value)
    delay(periodMs)
}

/** 规则统计的缓存键，清理页与规则页共用 */
internal fun ruleStatsKey(part: SqlPart, scope: RuleScope): String = "rule-stats:$scope:$part"
