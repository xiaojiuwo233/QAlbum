package com.xjw.qalbum.ui.cleanup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import com.xjw.qalbum.analytics.Analytics
import com.xjw.qalbum.analytics.elapsedMs
import com.xjw.qalbum.analytics.originalsDeleted
import com.xjw.qalbum.analytics.originalsRestored
import com.xjw.qalbum.analytics.trashPurged
import com.xjw.qalbum.analytics.trashRestored
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.RecycleBinSql
import com.xjw.qalbum.data.db.StatsCache
import com.xjw.qalbum.data.db.dao.BackupUnit
import com.xjw.qalbum.data.db.dao.CleanupDao
import com.xjw.qalbum.data.db.dao.TrashUnit
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.data.db.entity.QuarantineEntity
import com.xjw.qalbum.data.paging.RefreshGate
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.domain.model.SourceSort
import com.xjw.qalbum.domain.model.TimelineSection
import com.xjw.qalbum.service.cleanup.ArchiveManager
import com.xjw.qalbum.service.demo.DemoMode
import com.xjw.qalbum.service.cleanup.OriginalCompressor
import com.xjw.qalbum.service.cleanup.QuarantineManager
import com.xjw.qalbum.service.work.BackgroundTasks
import com.xjw.qalbum.ui.components.ScrollDirectory
import com.xjw.qalbum.ui.gallery.GalleryTimelineItem
import com.xjw.qalbum.ui.gallery.IndexedGrid
import com.xjw.qalbum.ui.imageloading.FileAccessPath
import com.xjw.qalbum.ui.imageloading.ImageEntityModel
import com.xjw.qalbum.ui.imageloading.demoSeed
import com.xjw.qalbum.data.paging.calmDuringBulkWrites
import com.xjw.qalbum.data.paging.throttle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil

/** 移入回收站的图，或压缩前保留的原图 */
enum class BinContent { DELETED, ORIGINALS }

/** 一类删除原因，[reasons] 是库里记的原文 */
data class ReasonFilter(val label: String, val reasons: List<String>, val count: Int)

/** 回收站页：同一次删除的同一张图的各版本为一组。操作在应用范围里执行，期间网格不变，结束后统一刷新 */
class RecycleBinViewModel(
    private val db: AppDatabase,
    private val quarantine: QuarantineManager,
    private val compressor: OriginalCompressor,
    private val archive: ArchiveManager,
    private val settings: SettingsRepository,
    private val tasks: BackgroundTasks,
    private val appScope: CoroutineScope,
    private val statsCache: StatsCache,
    private val demo: DemoMode,
    private val analytics: Analytics? = null,
) : ViewModel() {
    private val dao = db.cleanupDao()

    private val _content = MutableStateFlow(BinContent.DELETED)
    val content: StateFlow<BinContent> = _content.asStateFlow()

    /** 选中的删除原因，null 为全部 */
    private val _reason = MutableStateFlow<String?>(null)
    val reason: StateFlow<String?> = _reason.asStateFlow()

    val sort: StateFlow<SourceSort> = settings.recycleBinSort
        .stateIn(viewModelScope, SharingStarted.Eagerly, SourceSort.DATE_DESC)

    val columns: StateFlow<Int> = settings.galleryColumns
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsRepository.DEFAULT_GALLERY_COLUMNS)

    val fastScroll: StateFlow<Boolean> = settings.fastScrollEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val deletedStats: StateFlow<CleanupDao.QuarantineStatsRow> = dao.observeQuarantineStats().calmDuringBulkWrites()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CleanupDao.QuarantineStatsRow(0, 0))

    val originalStats: StateFlow<CleanupDao.QuarantineStatsRow> = db.originalBackupDao().observeStats().calmDuringBulkWrites()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CleanupDao.QuarantineStatsRow(0, 0))

    /** 按张数从多到少 */
    val reasons: StateFlow<List<ReasonFilter>> = dao.observeTrashReasons().calmDuringBulkWrites()
        .throttle()
        .map { rows ->
            rows.groupBy { trashReasonLabel(it.reason) }
                .map { (label, list) -> ReasonFilter(label, list.map { it.reason }, list.sumOf { it.count }) }
                .sortedByDescending { it.count }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val busy: StateFlow<Boolean> = CleanupOpState.busy.asStateFlow()

    fun setContent(next: BinContent) {
        _content.value = next
    }

    fun setReason(label: String?) {
        _reason.value = label
    }

    fun setSort(next: SourceSort) {
        appScope.launch { settings.setRecycleBinSort(next) }
    }

    fun setColumns(next: Int) {
        viewModelScope.launch { settings.setGalleryColumns(next) }
    }

    private data class Key(val content: BinContent, val sort: SourceSort, val reasons: List<String>?)

    /** 筛选的原因已经没有了，就显示全部 */
    private val key = combine(_content, settings.recycleBinSort, _reason, reasons) { content, order, label, all ->
        val chosen = if (content == BinContent.DELETED) label?.let { l -> all.firstOrNull { it.label == l }?.reasons } else null
        Key(content, order, chosen)
    }.distinctUntilChanged().shareIn(viewModelScope, SharingStarted.Eagerly, replay = 1)

    /** 操作期间关闭，结束后统一刷新 */
    private val refreshGate = RefreshGate()

    /** 看图时取到的各版本的回收站记录 */
    private val members = ConcurrentHashMap<Long, TrashUnit>()

    private val grid = IndexedGrid(db, refreshGate)

    val photos: Flow<PagingData<GalleryTimelineItem>> = key
        .flatMapLatest { k ->
            val deleted = k.content == BinContent.DELETED
            grid.items(
                if (deleted) RecycleBinSql.trashIndex(k.sort, k.reasons) else RecycleBinSql.backupIndex(k.sort),
                k.sort, if (deleted) "quarantine" else "original_backups",
                note = ::expiryNote, timeOf = { it.binTime() }, sizeOf = { it.binBytes() },
            ) { ids -> rows(k.content, ids) }
        }
        .cachedIn(viewModelScope)

    private suspend fun rows(content: BinContent, ids: List<Long>): Map<Long, GalleryTimelineItem.Photo> = when (content) {
        BinContent.DELETED -> dao.trashUnits(RecycleBinSql.trashUnits(ids)).associateBy({ it.image.id }) { GalleryTimelineItem.Photo(it.display(), it) }
        BinContent.ORIGINALS -> dao.backupUnits(RecycleBinSql.backupUnits(ids)).associateBy({ it.image.id }) { GalleryTimelineItem.Photo(it.display(), it) }
    }

    /** 操作后更新看图快照，去掉已不在回收站的；冲突或失败的还在 */
    suspend fun refreshed(photos: List<GalleryTimelineItem.Photo>): List<GalleryTimelineItem.Photo> = photos.chunked(SQL_CHUNK).flatMap { page ->
        val now = rows(_content.value, page.map { it.image.id })
        page.mapNotNull { now[it.image.id] }
    }

    val directory: StateFlow<ScrollDirectory?> = grid.directory
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    suspend fun sectionIds(section: TimelineSection): List<Long> = grid.sectionIds(section)

    suspend fun allIds(): Set<Long> = grid.allIds()

    /** 回收站里的图显示移入时生成的缩略图 */
    fun tileModel(photo: GalleryTimelineItem.Photo): Any = when (val tag = photo.tag) {
        is TrashUnit -> photo.image.fileAt(tag.thumbnail ?: tag.file)
        else -> originalModel(photo.image, tag, tile = true)
    }

    /** 回收站里的图读回收站里的文件；[tag] 见 [rows] */
    fun viewerModel(image: ImageEntity, tag: Any?): Any = when (tag) {
        is TrashUnit -> image.fileAt(tag.file)
        else -> originalModel(image, tag, tile = false)
    }

    /** 压缩前的原图显示压缩后的图片，它已不在原位置时读备份 */
    private fun originalModel(image: ImageEntity, tag: Any?, tile: Boolean): Any =
        if (tag is BackupUnit && image.status != "active" && image.status != "archived") image.fileAt(tag.file) else ImageEntityModel(image, tile)

    private fun ImageEntity.fileAt(path: String) = FileAccessPath(path, demoSeed, width, height)

    fun member(imageId: Long): TrashUnit? = members[imageId]

    /** 看图时这组的各个版本 */
    suspend fun versionsOf(unit: TrashUnit?): List<ImageEntity> {
        val group = unit?.takeIf { it.files >= 2 }?.groupId ?: return emptyList()
        val rows = dao.trashUnits(RecycleBinSql.trashMembers(group))
        rows.forEach { members[it.image.id] = it }
        return rows.map { it.display() }.takeIf { it.size >= 2 }.orEmpty()
    }

    // ---- 操作 ----

    /** 原位置已有文件、没有恢复的组，询问保留哪一份 */
    data class RestoreConflict(val quarantineIds: List<Long>, val thenArchive: Boolean)

    private val _conflict = MutableStateFlow<RestoreConflict?>(null)
    val conflict: StateFlow<RestoreConflict?> = _conflict.asStateFlow()

    fun dismissConflict() {
        _conflict.value = null
    }

    /** 恢复整组；[thenArchive] 为真时恢复后归档 */
    fun restore(imageIds: Collection<Long>, thenArchive: Boolean, onDone: () -> Unit) {
        val label = if (thenArchive) "恢复并归档" else "恢复"
        appScope.launchCleanupOp(label, demo) {
            quarantine.fileAccessError()?.let { error ->
                CleanupOpState.message.value = error
                return@launchCleanupOp
            }
            val records = records(imageIds)
            val started = System.nanoTime()
            val report = restoreGroups("正在$label…", records.map { it.id }, keepExisting = false, thenArchive)
            analytics?.trashRestored(records.size, report.groups.size, report.occupied.size, thenArchive, keepExisting = false, elapsedMs(started))
            val failed = records.size - report.groups.size - report.occupied.size
            CleanupOpState.message.value = listOfNotNull(
                restoredText(report.groups.size, thenArchive),
                if (failed > 0) "$failed 张恢复失败，请稍后重试" else null,
            ).joinToString("；").ifEmpty { null }
            if (report.occupied.isNotEmpty()) _conflict.value = RestoreConflict(report.occupied, thenArchive)
            onMain(onDone)
        }
    }

    /** 保留现有的文件，删掉回收站里的这几份 */
    fun keepExisting(conflict: RestoreConflict, onDone: () -> Unit) {
        _conflict.value = null
        val label = if (conflict.thenArchive) "恢复并归档" else "恢复"
        appScope.launchCleanupOp(label, demo) {
            val started = System.nanoTime()
            val report = restoreGroups("正在$label…", conflict.quarantineIds, keepExisting = true, conflict.thenArchive)
            analytics?.trashRestored(
                conflict.quarantineIds.size, report.groups.size, report.occupied.size, conflict.thenArchive, keepExisting = true, elapsedMs(started),
            )
            val failed = conflict.quarantineIds.size - report.groups.size
            CleanupOpState.message.value = listOfNotNull(
                restoredText(report.groups.size, conflict.thenArchive),
                if (failed > 0) "$failed 张恢复失败，请稍后重试" else null,
            ).joinToString("；").ifEmpty { null }
            onMain(onDone)
        }
    }

    private suspend fun restoreGroups(label: String, quarantineIds: List<Long>, keepExisting: Boolean, thenArchive: Boolean) =
        progress(label, quarantineIds.size) { report ->
            refreshGate.hold {
                quarantine.restoreAll(quarantineIds, keepExisting, report).also { result ->
                    if (thenArchive && result.restored.isNotEmpty()) archive.archive(result.restored)
                }
            }
        }

    /** 归档的图默认不在图库显示，提示去哪里找 */
    private suspend fun restoredText(count: Int, thenArchive: Boolean): String? = when {
        count == 0 -> null
        !thenArchive -> "已恢复 $count 张"
        settings.archiveVisible.first() -> "已恢复并归档 $count 张"
        else -> "已恢复并归档 $count 张，可在「归档」中查看"
    }

    fun purge(imageIds: Collection<Long>, onDone: () -> Unit) {
        appScope.launchCleanupOp("永久删除", demo) {
            val records = records(imageIds)
            var purged = 0
            val started = System.nanoTime()
            progress("正在永久删除…", records.size) { report ->
                refreshGate.hold {
                    var done = 0
                    records.chunked(PAGE).forEach { page ->
                        purged += quarantine.purgeByRecords(page)
                        done += page.size
                        report(done, records.size)
                    }
                }
            }
            analytics?.trashPurged("selected", records.size, purged, records.sumOf { it.size }, elapsedMs(started))
            CleanupOpState.message.value =
                if (purged == records.size) "已永久删除 $purged 张" else "已永久删除 $purged 张，${records.size - purged} 张删除失败，请稍后重试"
            onMain(onDone)
        }
    }

    fun purgeAll() {
        appScope.launchCleanupOp("清空回收站", demo) {
            val total = dao.countQuarantine()
            val last = dao.lastQuarantineId()
            var purged = 0
            var bytes = 0L
            val started = System.nanoTime()
            progress("正在清空回收站…", total) { report ->
                refreshGate.hold {
                    var processed = 0
                    var afterId = 0L
                    while (true) {
                        val page = dao.listQuarantinePaged(afterId, PAGE, last)
                        if (page.isEmpty()) break
                        afterId = page.last().id
                        purged += quarantine.purgeByRecords(page)
                        bytes += page.sumOf { it.size }
                        processed += page.size
                        report(processed.coerceAtMost(total), total)
                    }
                }
            }
            analytics?.trashPurged("all", total, purged, bytes, elapsedMs(started))
            CleanupOpState.message.value = "已永久删除 $purged 张"
        }
    }

    /** 换回压缩前的文件 */
    fun restoreOriginals(imageIds: Collection<Long>, onDone: () -> Unit) {
        appScope.launchCleanupOp("还原原图", demo) {
            val ids = imageIds.toList()
            var restored = 0
            progress("正在还原原图…", ids.size) { report ->
                refreshGate.hold {
                    ids.forEachIndexed { index, id ->
                        if (compressor.restore(id)) restored++
                        report(index + 1, ids.size)
                    }
                }
            }
            analytics?.originalsRestored("recycle_bin", ids.size, restored)
            CleanupOpState.message.value =
                if (restored == ids.size) "已还原 $restored 张原图" else "已还原 $restored 张，${ids.size - restored} 张还原失败：文件已变化、在回收站或无法访问"
            onMain(onDone)
        }
    }

    /** 保留压缩后的图片 */
    fun deleteOriginals(imageIds: Collection<Long>, onDone: () -> Unit) {
        appScope.launchCleanupOp("删除原图", demo) {
            val ids = imageIds.toList()
            var deleted = 0
            progress("正在删除原图…", ids.size) { report ->
                refreshGate.hold {
                    var done = 0
                    ids.chunked(PAGE).forEach { page ->
                        deleted += compressor.purgeByImageIds(page)
                        done += page.size
                        report(done, ids.size)
                    }
                }
            }
            analytics?.originalsDeleted("selected", deleted)
            CleanupOpState.message.value = "已删除 $deleted 张原图"
            onMain(onDone)
        }
    }

    fun deleteAllOriginals() {
        appScope.launchCleanupOp("删除全部原图", demo) {
            val total = originalStats.value.count
            val deleted = progress("正在删除原图…", total) { report ->
                refreshGate.hold { compressor.purgeAll { done -> report(done.coerceAtMost(total), total) } }
            }
            analytics?.originalsDeleted("all", deleted)
            CleanupOpState.message.value = "已删除 $deleted 张原图"
        }
    }

    /** 显示进度并登记为后台任务 */
    private suspend fun <T> progress(label: String, total: Int, block: suspend (report: (Int, Int) -> Unit) -> T): T {
        CleanupOpState.purgeProgress.value = PurgeProgress(0, total, label)
        try {
            return statsCache.hold {
                tasks.track(label.removePrefix("正在").removeSuffix("…"), cancellable = false) { handle ->
                    block { done, all ->
                        CleanupOpState.purgeProgress.value = PurgeProgress(done, all, label)
                        handle.update("已处理 $done / $all 张", done.toLong(), all.toLong())
                    }
                }
            }
        } finally {
            CleanupOpState.purgeProgress.value = null
        }
    }

    private suspend fun records(imageIds: Collection<Long>): List<QuarantineEntity> =
        imageIds.distinct().chunked(SQL_CHUNK).flatMap { dao.readyByImageIds(it) }

    private suspend fun onMain(block: () -> Unit) = withContext(Dispatchers.Main) { block() }

    private companion object {
        const val PAGE = 200
        const val SQL_CHUNK = 500
        const val DAY_MS = 24L * 60 * 60 * 1000
    }

    /** 标题后附上到期天数 */
    private fun expiryNote(photo: GalleryTimelineItem.Photo): String? {
        val expires = when (val tag = photo.tag) {
            is TrashUnit -> tag.expiresAt
            is BackupUnit -> tag.expiresAt
            else -> return null
        }
        val days = ceil((expires - System.currentTimeMillis()) / DAY_MS.toDouble()).toLong()
        return when {
            days > 3650 -> null
            days <= 0 -> "即将删除"
            else -> "$days 天后删除"
        }
    }
}

// 已移走的图片行存的是内部路径，显示时换回原位置
internal fun TrashUnit.display(): ImageEntity = image.copy(path = originalPath, variantCount = files, variantBytes = bytes)
private fun BackupUnit.display(): ImageEntity = image.copy(path = originalPath)

/** 移入回收站或压缩的时间 */
private fun GalleryTimelineItem.Photo.binTime(): Long = when (val tag = tag) {
    is TrashUnit -> tag.quarantinedAt
    is BackupUnit -> tag.createdAt
    else -> image.mtime
}

/** 整组合计，或原图备份的大小 */
private fun GalleryTimelineItem.Photo.binBytes(): Long = when (val tag = tag) {
    is TrashUnit -> tag.bytes
    is BackupUnit -> tag.originalSize
    else -> image.size
}

/** 删除原因的显示名，相近的合成一类 */
internal fun trashReasonLabel(reason: String): String = when (reason) {
    "用户批量删除", "用户手动删除" -> "手动删除"
    "保存后移入回收站" -> "保存后删除"
    "按 QQ 来源手动删除", "按 QQ 图片来源清理" -> "聊天来源"
    else -> when {
        reason.isBlank() -> "其他"
        TIME_RANGE.matches(reason) -> "按时间清理"
        else -> reason
    }
}

private val TIME_RANGE = Regex("\\d{4} 年( \\d{1,2} 月)?")
