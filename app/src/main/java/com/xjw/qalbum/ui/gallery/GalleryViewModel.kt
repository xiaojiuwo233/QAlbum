package com.xjw.qalbum.ui.gallery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.insertSeparators
import androidx.paging.map as pagingMap
import com.xjw.qalbum.access.ChatFeatures
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.data.paging.RefreshGate
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.ArchiveSql
import com.xjw.qalbum.data.repository.ImageRepository
import com.xjw.qalbum.domain.model.dayGroup
import com.xjw.qalbum.domain.model.sizeBucketId
import com.xjw.qalbum.domain.model.sizeBucketSection
import com.xjw.qalbum.domain.model.GallerySort
import com.xjw.qalbum.domain.model.SourceSort
import com.xjw.qalbum.domain.model.TimelineSection
import com.xjw.qalbum.service.cleanup.ArchiveManager
import com.xjw.qalbum.service.demo.DemoMode
import com.xjw.qalbum.ui.components.ScrollDirectory
import com.xjw.qalbum.service.cleanup.ImageFileManager
import com.xjw.qalbum.service.cleanup.QuarantineManager
import com.xjw.qalbum.ui.cleanup.PurgeProgress
import com.xjw.qalbum.service.cleanup.PictureDeleteOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map as flowMap
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import com.xjw.qalbum.service.work.BackgroundTasks

/** 图库与归档页 */
class GalleryViewModel(
    db: AppDatabase,
    private val imageRepository: ImageRepository,
    private val imageFileManager: ImageFileManager,
    private val quarantineManager: QuarantineManager,
    private val archive: ArchiveManager,
    private val settings: SettingsRepository,
    private val appScope: CoroutineScope,
    private val tasks: BackgroundTasks,
    chatFeatures: ChatFeatures,
    private val demo: DemoMode,
) : ViewModel() {

    val galleryColumns: StateFlow<Int> = settings.galleryColumns
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsRepository.DEFAULT_GALLERY_COLUMNS)

    val gallerySort: StateFlow<GallerySort> = settings.gallerySort
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), GallerySort.DATE_DESC)

    val largeThresholdBytes: StateFlow<Long> = settings.galleryLargeThresholdBytes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsRepository.DEFAULT_LARGE_THRESHOLD_BYTES)

    fun setColumns(columns: Int) {
        viewModelScope.launch { settings.setGalleryColumns(columns) }
    }

    fun setSort(sort: GallerySort) {
        viewModelScope.launch { settings.setGallerySort(sort) }
    }

    fun setLargeThreshold(bytes: Long) {
        viewModelScope.launch { settings.setGalleryLargeThresholdBytes(bytes) }
    }

    val stackVariants: StateFlow<Boolean> = settings.galleryStackVariants
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val chatAvailable: StateFlow<Boolean> = chatFeatures.available
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val fastScroll: StateFlow<Boolean> = settings.fastScrollEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    // ---- 时间线 ----

    /** 批量删除期间关闭，结束后统一刷新 */
    private val refreshGate = RefreshGate()

    // 分组计数缓存成热流：扫描与清理时网格频繁重建，每次都重算会拖慢显示。按是否合并各一份
    private val timelineDateBucketCounts: Map<Boolean, StateFlow<Map<Long, Int>?>> =
        listOf(false, true).associateWith { stacked ->
            imageRepository.observeTimelineDateBucketCounts(stacked)
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
        }

    private val timelineSizeBucketCounts: Map<Boolean, StateFlow<Map<Long, Int>?>> =
        listOf(false, true).associateWith { stacked ->
            imageRepository.observeTimelineSizeBucketCounts(stacked)
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
        }

    private val sortAndStack = combine(settings.gallerySort, settings.galleryStackVariants) { sort, stacked -> sort to stacked }
        // 其他设置写入也会重发，不去重会重建 Pager 并回到顶部
        .distinctUntilChanged()

    val archiveSort: StateFlow<SourceSort> = settings.archiveSort
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SourceSort.DATE_DESC)

    fun setArchiveSort(sort: SourceSort) {
        viewModelScope.launch { settings.setArchiveSort(sort) }
    }

    /** 归档图的状态随显示设置变化（见 ArchiveManager.statusesOf） */
    private val archiveQuery = combine(archive.pageStatuses, settings.archiveSort) { statuses, sort -> statuses to sort }.distinctUntilChanged()

    val timeline: Flow<PagingData<GalleryTimelineItem>> =
        sortAndStack
            .flatMapLatest { (sort, stacked) ->
                when (sort) {
                    // 与排序一致，否则标题会重复
                    GallerySort.SIZE_DESC -> imageRepository
                        .timelinePager(sort, stacked, refreshGate)
                        .withSizeHeaders(timelineSizeBucketCounts.getValue(stacked), if (stacked) StackedSize else FileSize)

                    GallerySort.DATE_DESC, GallerySort.DATE_ASC -> imageRepository
                        .timelinePager(sort, stacked, refreshGate)
                        .withDateHeaders(timelineDateBucketCounts.getValue(stacked))
                }
            }.cachedIn(viewModelScope)

    val timelineDirectory: StateFlow<ScrollDirectory?> =
        sortAndStack
            .flatMapLatest { (sort, stacked) ->
                when (sort) {
                    GallerySort.SIZE_DESC -> timelineSizeBucketCounts.getValue(stacked).flowMap { counts -> counts?.let(::sizeDirectory) }
                    GallerySort.DATE_DESC, GallerySort.DATE_ASC -> timelineDateBucketCounts.getValue(stacked)
                        .flowMap { counts -> counts?.let { dateDirectory(it, ascending = sort == GallerySort.DATE_ASC) } }
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** 合并显示时只取代表图 */
    suspend fun sectionIds(section: TimelineSection): List<Long> {
        val stacked = settings.galleryStackVariants.first()
        return when (section) {
            is TimelineSection.Day -> imageRepository.timelineIdsBetween(section.from, section.until, stacked)
            is TimelineSection.Size -> imageRepository.timelineIdsBySize(section.low, section.high, stacked)
        }
    }

    // ---- 归档页 ----

    private val archiveGrid = IndexedGrid(db, refreshGate)

    val archiveTimeline: Flow<PagingData<GalleryTimelineItem>> =
        archiveQuery
            .flatMapLatest { (statuses, sort) ->
                val pages = archiveGrid.pages(ArchiveSql.index(statuses, sort), sort, "images", rows = imageRepository::byIds)
                if (sort.byDate) pages.withDateHeaders(archiveGrid.counts) else pages.withSizeHeaders(archiveGrid.counts)
            }
            .cachedIn(viewModelScope)

    val archiveDirectory: StateFlow<ScrollDirectory?> = archiveGrid.directory
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    suspend fun archiveSectionIds(section: TimelineSection): List<Long> = archiveGrid.sectionIds(section)

    val archiveVisible: StateFlow<Boolean> = settings.archiveVisible
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val exportSubdirs: StateFlow<List<String>> = settings.exportSubdirs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun createSubdir(name: String) = settings.addExportSubdir(name)

    /** 保存到相册；[alsoTrash] 为真时，只把保存成功的移入回收站 */
    fun saveImages(
        ids: Set<Long>, subdir: String?, alsoTrash: Boolean, includeArchived: Boolean = false,
        onDone: (saved: Int, failed: Int) -> Unit = { _, _ -> },
    ) {
        if (demo.blocks()) return
        appScope.launch {
            val savedIds = imageFileManager.exportAll(ids, subdir, from = if (includeArchived) "archive" else "gallery", thenTrash = alsoTrash)
            if (alsoTrash && savedIds.isNotEmpty()) {
                // 不合并显示时只处理选中的文件
                val whole = includeArchived || settings.galleryStackVariants.first()
                refreshGate.hold {
                    quarantineManager.quarantineBatch(
                        savedIds.map { it to "保存后移入回收站" },
                        options = PictureDeleteOptions(linkedVersions = whole, includeArchived = includeArchived),
                    )
                }
            }
            withContext(Dispatchers.Main) { onDone(savedIds.size, ids.size - savedIds.size) }
        }
    }

    fun archiveImages(ids: Set<Long>, onDone: (Int) -> Unit = {}) {
        if (demo.blocks()) return
        viewModelScope.launch { onDone(archive.archive(ids, from = "gallery")) }
    }

    fun unarchiveImages(ids: Set<Long>, onDone: (Int) -> Unit = {}) {
        if (demo.blocks()) return
        viewModelScope.launch { onDone(archive.unarchive(ids, from = "archive")) }
    }

    // 批量操作在应用范围里执行：中途取消会留下已移动但没写库的文件

    /** 批量删除的进度 */
    private val _deleteProgress = MutableStateFlow<PurgeProgress?>(null)
    val deleteProgress: StateFlow<PurgeProgress?> = _deleteProgress.asStateFlow()

    fun moveImagesToTrash(ids: Set<Long>, options: PictureDeleteOptions = PictureDeleteOptions(), onDone: (Int) -> Unit = {}) {
        if (demo.blocks()) return
        appScope.launch {
            val count = withDeleteProgress("正在移入回收站…") { progress ->
                quarantineManager.quarantinePictures(ids, options, "用户批量删除", onProgress = progress, from = deleteSource(options))
            }.selectedProcessed
            withContext(Dispatchers.Main) { onDone(count) }
        }
    }

    fun deleteImagesPermanently(ids: Set<Long>, options: PictureDeleteOptions = PictureDeleteOptions(), onDone: (Int) -> Unit = {}) {
        if (demo.blocks()) return
        appScope.launch {
            val count = withDeleteProgress("正在永久删除…") { progress ->
                quarantineManager.deletePicturesPermanently(ids, options, onProgress = progress, from = deleteSource(options))
            }.selectedProcessed
            withContext(Dispatchers.Main) { onDone(count) }
        }
    }

    /** 统计用的入口名 */
    private fun deleteSource(options: PictureDeleteOptions) = if (options.includeArchived) "archive" else "gallery"

    /** 显示进度并登记为后台任务 */
    private suspend fun <T> withDeleteProgress(label: String, block: suspend (onProgress: (Int, Int) -> Unit) -> T): T =
        tasks.track(label.removePrefix("正在").removeSuffix("…"), cancellable = false) { handle ->
            try {
                refreshGate.hold {
                    block { done, total ->
                        _deleteProgress.value = PurgeProgress(done, total, label)
                        handle.update("已处理 $done / $total 张", done.toLong(), total.toLong())
                    }
                }
            } finally {
                _deleteProgress.value = null
            }
        }
}

sealed class GalleryTimelineItem {
    /** 分组标题，[key] 唯一且稳定 */
    data class Header(val key: String, val label: String, val section: TimelineSection) : GalleryTimelineItem()

    /** [tag] 由页面附带，网格不读取 */
    data class Photo(val image: ImageEntity, val tag: Any? = null) : GalleryTimelineItem()
}

/** 分组用的大小：文件自身，或整组合计 */
internal val FileSize: (ImageEntity) -> Long = { it.size }
internal val StackedSize: (ImageEntity) -> Long = { it.variantBytes }

/** [counts] 为 null 时等到有值再插入标题 */
internal fun Flow<PagingData<ImageEntity>>.withDateHeaders(
    bucketCounts: Flow<Map<Long, Int>?>,
): Flow<PagingData<GalleryTimelineItem>> =
    flowMap { data -> data.pagingMap { GalleryTimelineItem.Photo(it) } }.withDayHeaders(bucketCounts) { it.image.mtime }

internal fun Flow<PagingData<ImageEntity>>.withSizeHeaders(
    bucketCounts: Flow<Map<Long, Int>?>,
    sizeOf: (ImageEntity) -> Long = FileSize,
): Flow<PagingData<GalleryTimelineItem>> =
    flowMap { data -> data.pagingMap { GalleryTimelineItem.Photo(it) } }.withSizeBuckets(bucketCounts) { sizeOf(it.image) }

/** 按 [timeOf] 所在的日期插入标题，[note] 附在后面 */
internal fun Flow<PagingData<GalleryTimelineItem.Photo>>.withDayHeaders(
    bucketCounts: Flow<Map<Long, Int>?>,
    note: (GalleryTimelineItem.Photo) -> String? = { null },
    timeOf: (GalleryTimelineItem.Photo) -> Long,
): Flow<PagingData<GalleryTimelineItem>> =
    flowMap { pagingData: PagingData<GalleryTimelineItem.Photo> ->
        val counts = HeaderCounts(bucketCounts)
        // 相邻的图多在同一天，记住上一组
        var group: Pair<Long, TimelineSection.Day>? = null
        pagingData.insertSeparators<GalleryTimelineItem.Photo, GalleryTimelineItem> { before, after ->
            if (after == null) return@insertSeparators null
            val time = timeOf(after)
            val (key, day) = group?.takeIf { time in it.second } ?: dayGroup(time).also { group = it }
            if (before != null && timeOf(before) in day) return@insertSeparators null
            val label = headerLabel(dayLabel(time), counts.get()[key])
            GalleryTimelineItem.Header(
                key = "d-$key",
                // 全角括号自带留白
                label = label + note(after)?.let { if (label.endsWith("）")) "· $it" else " · $it" }.orEmpty(),
                section = day,
            )
        }
    }

/** 按 [sizeOf] 的大小插入标题，分组规则见 [buckets] */
internal fun Flow<PagingData<GalleryTimelineItem.Photo>>.withSizeBuckets(
    bucketCounts: Flow<Map<Long, Int>?>,
    buckets: SizeBucketing = ImageSizeBuckets,
    sizeOf: (GalleryTimelineItem.Photo) -> Long,
): Flow<PagingData<GalleryTimelineItem>> =
    flowMap { pagingData: PagingData<GalleryTimelineItem.Photo> ->
        val counts = HeaderCounts(bucketCounts)
        pagingData.insertSeparators<GalleryTimelineItem.Photo, GalleryTimelineItem> { before, after ->
            if (after == null) return@insertSeparators null
            val key = buckets.bucketOf(sizeOf(after))
            if (before != null && buckets.bucketOf(sizeOf(before)) == key) return@insertSeparators null
            GalleryTimelineItem.Header(key = "s-$key", label = headerLabel(buckets.labelOf(key), counts.get()[key]), section = buckets.sectionOf(key))
        }
    }

/** 大小分组的规则，视频另有一套 */
internal interface SizeBucketing {
    fun bucketOf(size: Long): Long
    fun labelOf(bucket: Long): String
    fun sectionOf(bucket: Long): TimelineSection.Size
}

internal object ImageSizeBuckets : SizeBucketing {
    override fun bucketOf(size: Long): Long = sizeBucketId(size)
    override fun labelOf(bucket: Long): String = sizeBucketLabel(sizeBucketSection(bucket).low)
    override fun sectionOf(bucket: Long): TimelineSection.Size = sizeBucketSection(bucket)
}

/** 分组计数，插入第一个标题时才取，与当时的网格一致 */
private class HeaderCounts(private val source: Flow<Map<Long, Int>?>) {
    private var counts: Map<Long, Int>? = null

    suspend fun get(): Map<Long, Int> = counts ?: source.filterNotNull().first().also { counts = it }
}

private fun headerLabel(label: String, count: Int?): String =
    if (count == null) label else "$label（$count）"

// ---- 日期分桶 ----

private val dateFormatter = SimpleDateFormat("yyyy年M月d日", Locale.CHINA)

private fun dayLabel(timestampMs: Long): String {
    val target = Calendar.getInstance().apply { timeInMillis = timestampMs }
    val today = Calendar.getInstance()
    val yesterday = (today.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
    return when {
        sameDay(target, today) -> "今天"
        sameDay(target, yesterday) -> "昨天"
        else -> dateFormatter.format(Date(timestampMs))
    }
}

private fun sameDay(a: Calendar, b: Calendar): Boolean =
    a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
        a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)

/** 日期目录。刻度跨年时为年份，只有一年时为月份；[counts] 的键同 date_bucket */
internal fun dateDirectory(counts: Map<Long, Int>, ascending: Boolean): ScrollDirectory {
    val keys = counts.keys.sorted().let { if (ascending) it else it.reversed() }
    val severalYears = keys.map { it / 1000 }.distinct().size > 1
    val calendar = Calendar.getInstance()
    var previousMark: String? = null
    val entries = keys.map { key ->
        val year = (key / 1000).toInt()
        calendar.clear()
        calendar.set(Calendar.YEAR, year)
        calendar.set(Calendar.DAY_OF_YEAR, (key % 1000).toInt())
        val month = calendar.get(Calendar.MONTH) + 1
        val day = calendar.get(Calendar.DAY_OF_MONTH)
        val mark = if (severalYears) "$year" else "${month}月"
        val entry = ScrollDirectory.Entry(counts.getValue(key), "${year}年${month}月${day}日", mark.takeIf { it != previousMark }, key = "d-$key")
        previousMark = mark
        entry
    }
    return ScrollDirectory(entries)
}

/** 大小目录，MB 级的组作为刻度 */
internal fun sizeDirectory(counts: Map<Long, Int>, ascending: Boolean = false, buckets: SizeBucketing = ImageSizeBuckets): ScrollDirectory {
    var belowMegabyte = false
    val entries = counts.keys.sortedBy { buckets.sectionOf(it).low }.let { if (ascending) it else it.reversed() }.map { bucket ->
        val section = buckets.sectionOf(bucket)
        val mark = when {
            section.low >= BYTES_MB -> buckets.labelOf(bucket)
            !belowMegabyte -> "1 MB 以下".also { belowMegabyte = true }
            else -> null
        }
        ScrollDirectory.Entry(counts.getValue(bucket), buckets.labelOf(bucket), mark, key = "s-$bucket")
    }
    return ScrollDirectory(entries)
}

private const val BYTES_MB = 1024L * 1024L
private const val BYTES_100KB = 100L * 1024L
private const val BYTES_10KB = 10L * 1024L

internal fun sizeBucketLabel(size: Long): String = when {
    size >= 10 * BYTES_MB -> "10 MB 以上"
    size >= BYTES_MB -> "${size / BYTES_MB} MB"
    size >= BYTES_100KB -> "${(size / BYTES_100KB) * 100} KB"
    size >= BYTES_10KB -> "${(size / BYTES_10KB) * 10} KB"
    else -> "10 KB 以下"
}
