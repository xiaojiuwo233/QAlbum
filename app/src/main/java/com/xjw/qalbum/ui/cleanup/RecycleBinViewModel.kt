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
import com.xjw.qalbum.service.cleanup.ArchiveManager
import com.xjw.qalbum.service.demo.DemoMode
import com.xjw.qalbum.service.cleanup.OriginalCompressor
import com.xjw.qalbum.service.cleanup.QuarantineManager
import com.xjw.qalbum.service.cleanup.SkipReason
import com.xjw.qalbum.service.cleanup.failure
import com.xjw.qalbum.service.work.BackgroundTasks
import com.xjw.qalbum.ui.components.PreviewSnapshot
import com.xjw.qalbum.ui.components.ScrollDirectory
import com.xjw.qalbum.ui.gallery.GalleryTimelineItem
import com.xjw.qalbum.ui.gallery.GridLocator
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
import kotlin.math.ceil
import kotlinx.coroutines.flow.SharedFlow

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

    /** 压缩或还原后文件已替换的图片 */
    val compressedChanges: SharedFlow<Set<Long>> = compressor.changes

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

    private val grid = IndexedGrid(db, refreshGate)

    val photos: Flow<PagingData<GalleryTimelineItem>> = key
        .flatMapLatest { k ->
            val deleted = k.content == BinContent.DELETED
            grid.items(
                if (deleted) RecycleBinSql.trashIndex(k.sort, k.reasons) else RecycleBinSql.backupIndex(k.sort),
                k.sort, if (deleted) "quarantine" else "original_backups",
                note = ::expiryNote,
            ) { ids -> rows(k.content, ids) }
        }
        .cachedIn(viewModelScope)

    private suspend fun rows(content: BinContent, ids: List<Long>): Map<Long, GalleryTimelineItem.Photo> = when (content) {
        BinContent.DELETED -> dao.trashUnits(RecycleBinSql.trashUnits(ids)).associateBy({ it.image.id }) { GalleryTimelineItem.Photo(it.display(), it) }
        BinContent.ORIGINALS -> dao.backupUnits(RecycleBinSql.backupUnits(ids)).associateBy({ it.image.id }) { GalleryTimelineItem.Photo(it.display(), it) }
    }

    val directory: StateFlow<ScrollDirectory?> = grid.directory
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val locator = GridLocator(grid, viewModelScope, settings::setRecycleBinSort)

    suspend fun sectionIds(group: Long): List<Long> = grid.sectionIds(group)

    suspend fun allIds(): Set<Long> = grid.allIds()

    /** 所选图片的合计大小，全选时直接用统计的结果 */
    suspend fun bytesOf(imageIds: Collection<Long>): Long {
        val originals = _content.value == BinContent.ORIGINALS
        val all = (if (originals) originalStats else deletedStats).value
        if (imageIds.size == all.count) return all.bytes
        return imageIds.chunked(SQL_CHUNK).sumOf { dao.total(if (originals) RecycleBinSql.backupTotal(it) else RecycleBinSql.trashTotal(it)).bytes }
    }

    internal fun preview(photo: GalleryTimelineItem.Photo): PreviewSnapshot? = grid.preview(photo)

    /** 回收站里的图显示移入时生成的缩略图；原图备份显示压缩后的图片，它已不在原位置时才读备份 */
    fun tileModel(photo: GalleryTimelineItem.Photo): Any = when (val tag = photo.tag) {
        is TrashUnit -> photo.image.fileAt(tag.thumbnail ?: tag.file)
        is BackupUnit -> if (tag.image.status in listOf("active", "archived")) ImageEntityModel(tag.image, tile = true) else photo.image.fileAt(tag.file)
        else -> ImageEntityModel(photo.image, tile = true)
    }

    /** 看图时读回收站或备份里的文件 */
    fun viewerModel(photo: GalleryTimelineItem.Photo): Any = when (val tag = photo.tag) {
        is TrashUnit -> photo.image.fileAt(tag.file)
        is BackupUnit -> photo.image.fileAt(tag.file)
        else -> ImageEntityModel(photo.image)
    }

    private fun ImageEntity.fileAt(path: String) = FileAccessPath(path, demoSeed, width, height)

    /** 看图时这组的各个版本，不足两个时为空 */
    suspend fun versionsOf(photo: GalleryTimelineItem.Photo): List<GalleryTimelineItem.Photo> {
        val group = (photo.tag as? TrashUnit)?.takeIf { it.files >= 2 }?.groupId ?: return emptyList()
        return dao.trashUnits(RecycleBinSql.trashMembers(group)).map { GalleryTimelineItem.Photo(it.display(), it) }.takeIf { it.size >= 2 }.orEmpty()
    }

    // ---- 操作 ----

    /** 原位置已有文件、没有恢复的组，询问保留哪一份 */
    data class RestoreConflict(val quarantineIds: List<Long>, val imageIds: Collection<Long>, val thenArchive: Boolean)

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
            val report = restoreGroups(label, records.map { it.id }, keepExisting = false, thenArchive)
            analytics?.trashRestored(records.size, report.groups.size, report.occupied.size, thenArchive, keepExisting = false, elapsedMs(started))
            CleanupOpState.message.value =
                listOfNotNull(restoredText(report.groups.size, thenArchive), report.failed.failure("恢复")).joinToString("；").ifEmpty { null }
            if (report.occupied.isNotEmpty()) _conflict.value = RestoreConflict(report.occupied, imageIds, thenArchive)
            onMain(onDone)
        }
    }

    /** 保留现有的文件，删掉回收站里的这几份 */
    fun keepExisting(conflict: RestoreConflict, onDone: () -> Unit) {
        _conflict.value = null
        val label = if (conflict.thenArchive) "恢复并归档" else "恢复"
        appScope.launchCleanupOp(label, demo) {
            val started = System.nanoTime()
            val report = restoreGroups(label, conflict.quarantineIds, keepExisting = true, conflict.thenArchive)
            analytics?.trashRestored(
                conflict.quarantineIds.size, report.groups.size, report.occupied.size, conflict.thenArchive, keepExisting = true, elapsedMs(started),
            )
            CleanupOpState.message.value =
                listOfNotNull(restoredText(report.groups.size, conflict.thenArchive), report.failed.failure("恢复")).joinToString("；").ifEmpty { null }
            onMain(onDone)
        }
    }

    private suspend fun restoreGroups(label: String, quarantineIds: List<Long>, keepExisting: Boolean, thenArchive: Boolean) =
        progress(label, quarantineIds.size) { report ->
            quarantine.restoreAll(quarantineIds, keepExisting, report).also { result ->
                if (thenArchive && result.restored.isNotEmpty()) archive.archive(result.restored)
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
            progress("永久删除", records.size) { report ->
                var done = 0
                records.chunked(PAGE).forEach { page ->
                    purged += quarantine.purgeByRecords(page)
                    done += page.size
                    report(done, records.size)
                }
            }
            analytics?.trashPurged("selected", records.size, purged, records.sumOf { it.size }, elapsedMs(started))
            CleanupOpState.message.value = "已永久删除 $purged 张" + undeleted(records.size - purged)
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
            progress("清空回收站", total) { report ->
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
            analytics?.trashPurged("all", total, purged, bytes, elapsedMs(started))
            CleanupOpState.message.value = "已永久删除 $purged 张" + undeleted(total - purged)
        }
    }

    private fun undeleted(count: Int): String = if (count > 0) "，$count 张删除失败，请稍后重试" else ""

    /** 换回压缩前的文件 */
    fun restoreOriginals(imageIds: Collection<Long>, onDone: () -> Unit) {
        appScope.launchCleanupOp("还原原图", demo) {
            val ids = imageIds.toList()
            var restored = 0
            val failed = HashMap<SkipReason, Int>()
            progress("还原原图", ids.size) { report ->
                ids.forEachIndexed { index, id ->
                    val problem = compressor.restore(id)
                    if (problem == null) restored++ else failed.merge(problem, 1, Int::plus)
                    report(index + 1, ids.size)
                }
                // 归档过的重新隐藏
                archive.sync()
            }
            analytics?.originalsRestored("recycle_bin", ids.size, restored)
            CleanupOpState.message.value =
                listOfNotNull("已还原 $restored 张原图".takeIf { restored > 0 }, failed.failure("还原")).joinToString("；")
            onMain(onDone)
        }
    }

    /** 保留压缩后的图片 */
    fun deleteOriginals(imageIds: Collection<Long>, onDone: () -> Unit) {
        appScope.launchCleanupOp("删除原图", demo) {
            val ids = imageIds.toList()
            var deleted = 0
            progress("删除原图", ids.size) { report ->
                var done = 0
                ids.chunked(PAGE).forEach { page ->
                    deleted += compressor.purgeByImageIds(page)
                    done += page.size
                    report(done, ids.size)
                }
            }
            analytics?.originalsDeleted("selected", deleted)
            CleanupOpState.message.value = "已删除 $deleted 张原图" + undeleted(ids.size - deleted)
            onMain(onDone)
        }
    }

    fun deleteAllOriginals() {
        appScope.launchCleanupOp("删除全部原图", demo) {
            val total = originalStats.value.count
            val deleted = progress("删除原图", total) { report ->
                compressor.purgeAll { done -> report(done.coerceAtMost(total), total) }
            }
            analytics?.originalsDeleted("all", deleted)
            CleanupOpState.message.value = "已删除 $deleted 张原图" + undeleted(total - deleted)
        }
    }

    /** 显示进度，期间网格不变，统计也暂停 */
    private suspend fun <T> progress(label: String, total: Int, block: suspend (report: (Int, Int) -> Unit) -> T): T =
        statsCache.hold { tasks.withProgress(label, total, refreshGate, block = block) }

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
private fun BackupUnit.display(): ImageEntity =
    image.copy(path = originalPath, size = originalSize, width = originalWidth, height = originalHeight)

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
