package com.xjw.qalbum.ui.gallery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import com.xjw.qalbum.access.ChatFeatures
import com.xjw.qalbum.data.paging.RefreshGate
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.ArchiveSql
import com.xjw.qalbum.data.db.TimelineSql
import com.xjw.qalbum.domain.model.GallerySort
import com.xjw.qalbum.domain.model.SourceSort
import com.xjw.qalbum.domain.model.TimelineSection
import com.xjw.qalbum.service.cleanup.ArchiveManager
import com.xjw.qalbum.service.demo.DemoMode
import com.xjw.qalbum.ui.components.ScrollDirectory
import com.xjw.qalbum.service.cleanup.ImageFileManager
import com.xjw.qalbum.service.cleanup.QuarantineManager
import com.xjw.qalbum.ui.cleanup.PurgeProgress
import com.xjw.qalbum.ui.common.saveResultText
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
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.xjw.qalbum.service.work.BackgroundTasks

/** 图库与归档页 */
class GalleryViewModel(
    db: AppDatabase,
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

    private val timelineGrid = IndexedGrid(db, refreshGate)

    val timeline: Flow<PagingData<GalleryTimelineItem>> =
        combine(settings.gallerySort, settings.galleryStackVariants) { sort, stacked -> sort.order to stacked }
            // 其他设置写入也会重发，不去重会重建 Pager 并回到顶部
            .distinctUntilChanged()
            .flatMapLatest { (sort, stacked) -> timelineGrid.images(TimelineSql.index(sort, stacked), sort, "images", stacked = stacked) }
            .cachedIn(viewModelScope)

    val timelineDirectory: StateFlow<ScrollDirectory?> = timelineGrid.directory
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** 合并显示时只取代表图 */
    suspend fun sectionIds(section: TimelineSection): List<Long> = timelineGrid.sectionIds(section)

    // ---- 归档页 ----

    val archiveSort: StateFlow<SourceSort> = settings.archiveSort
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SourceSort.DATE_DESC)

    fun setArchiveSort(sort: SourceSort) {
        viewModelScope.launch { settings.setArchiveSort(sort) }
    }

    private val archiveGrid = IndexedGrid(db, refreshGate)

    val archiveTimeline: Flow<PagingData<GalleryTimelineItem>> =
        // 归档图的状态随显示设置变化（见 ArchiveManager.statusesOf）
        combine(archive.pageStatuses, settings.archiveSort, ::Pair)
            .distinctUntilChanged()
            .flatMapLatest { (statuses, sort) -> archiveGrid.images(ArchiveSql.index(statuses, sort), sort, "images") }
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
    fun saveImages(ids: Set<Long>, subdir: String?, alsoTrash: Boolean, includeArchived: Boolean = false, onDone: (message: String) -> Unit) {
        if (demo.blocks()) return
        appScope.launch {
            val saved = imageFileManager.exportAll(ids, subdir, from = if (includeArchived) "archive" else "gallery", thenTrash = alsoTrash)
            val trashed = if (alsoTrash) {
                // 不合并显示时只处理选中的文件
                val whole = includeArchived || settings.galleryStackVariants.first()
                val options = PictureDeleteOptions(linkedVersions = whole, includeArchived = includeArchived)
                refreshGate.hold { quarantineManager.quarantinePictures(saved, options, "保存后移入回收站") }.selectedProcessed
            } else {
                null
            }
            withContext(Dispatchers.Main) { onDone(saveResultText(ids.size, saved.size, trashed)) }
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
