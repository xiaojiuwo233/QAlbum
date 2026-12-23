package com.xjw.qalbum.ui.sources

import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import com.xjw.qalbum.data.db.dao.QqArchiveCounts
import com.xjw.qalbum.data.db.dao.QqSourceCounts
import com.xjw.qalbum.data.db.dao.QqContent
import com.xjw.qalbum.data.db.dao.QqScopeIds
import com.xjw.qalbum.data.db.dao.QqScopeSql
import com.xjw.qalbum.data.db.dao.QqSourceFacet
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.data.db.entity.QqAutoArchiveEntity
import com.xjw.qalbum.data.paging.RefreshGate
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.data.repository.ImageRepository
import com.xjw.qalbum.domain.model.SourceSort
import com.xjw.qalbum.domain.model.TimelineSection
import com.xjw.qalbum.qq.QqSourceRepository
import com.xjw.qalbum.qq.QqSourceScope
import com.xjw.qalbum.service.cleanup.ArchiveManager
import com.xjw.qalbum.service.cleanup.ExternalViewTarget
import com.xjw.qalbum.service.cleanup.ImageFileManager
import com.xjw.qalbum.service.cleanup.QuarantineManager
import com.xjw.qalbum.service.demo.DemoMode
import com.xjw.qalbum.ui.cleanup.PurgeProgress
import com.xjw.qalbum.ui.common.formatCountExact
import com.xjw.qalbum.ui.components.ScrollDirectory
import com.xjw.qalbum.ui.gallery.FileSize
import com.xjw.qalbum.service.cleanup.PictureDeleteOptions
import com.xjw.qalbum.service.cleanup.rules.CleanupRule
import com.xjw.qalbum.ui.gallery.GalleryTimelineItem
import com.xjw.qalbum.ui.gallery.IndexedGrid
import com.xjw.qalbum.ui.gallery.StackedSize
import com.xjw.qalbum.ui.gallery.withDateHeaders
import com.xjw.qalbum.ui.gallery.withSizeHeaders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.xjw.qalbum.service.work.BackgroundTasks
import com.xjw.qalbum.data.paging.calmDuringBulkWrites

/**
 * 整体清理前的确认：[counts] 为 null 时正在统计，[olderThanMonths] 为 0 时不限；[now] 是打开弹窗的时间，
 * 统计与执行用同一个截止时间
 */
data class QqTrashConfirmation(
    val scope: QqSourceScope,
    val ids: QqScopeIds,
    val counts: QqSourceCounts?,
    val includeShared: Boolean = false,
    val contents: Set<QqContent> = setOf(QqContent.IMAGES, QqContent.THUMBNAILS),
    val linkedVersions: Boolean = true,
    val olderThanMonths: Int = 0,
    val now: Long = System.currentTimeMillis(),
) {
    /** null 为不限 */
    val before: Long? get() = olderThanMonths.takeIf { it > 0 }?.let { CleanupRule.monthsBefore(now, it) }
}

/** 分类的查找结果，[facet] 为 null 表示没有找到 */
data class FacetLookup(val facet: QqSourceFacet?)

/** 网格的查询条件 */
private data class BrowseKey(val ids: QqScopeIds, val content: QqContent, val sort: SourceSort, val stacked: Boolean) {
    /** 缩略图不合并 */
    val stackedImages: Boolean get() = stacked && content == QqContent.IMAGES
}

/** 来源浏览页。张数与占用直接取统计缓存，操作在应用范围里执行，返回上一页也继续 */
class QqSourceBrowseViewModel(
    val target: SourceBrowseTarget,
    private val repository: QqSourceRepository,
    private val settings: SettingsRepository,
    private val images: ImageRepository,
    private val imageFiles: ImageFileManager,
    private val quarantine: QuarantineManager,
    private val archive: ArchiveManager,
    private val appScope: CoroutineScope,
    private val tasks: BackgroundTasks,
    private val demo: DemoMode,
) : ViewModel() {
    private val dao = repository.dao

    val content = MutableStateFlow(QqContent.IMAGES)

    /** 会话页为成员，发送人页为会话，null 为不筛选 */
    val filter = MutableStateFlow<QqSourceFacet?>(null)
    val filterSearch = MutableStateFlow("")

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    val sort: StateFlow<SourceSort> = settings.qqSourceSort
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SourceSort.DATE_DESC)

    val columns: StateFlow<Int> = settings.galleryColumns
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsRepository.DEFAULT_GALLERY_COLUMNS)

    val fastScroll: StateFlow<Boolean> = settings.fastScrollEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val stacked: StateFlow<Boolean> = settings.galleryStackVariants
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val exportSubdirs: StateFlow<List<String>> = settings.exportSubdirs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** 「全部」由汇总合成 */
    val lookup: StateFlow<FacetLookup?> = when (target.kind) {
        SourceKind.CONVERSATION -> demo.facet(dao.observeFacet(0, target.key)).calmDuringBulkWrites()
        SourceKind.SENDER -> demo.facet(dao.observeFacet(1, target.key)).calmDuringBulkWrites()
        SourceKind.ALL -> dao.observeSummary().calmDuringBulkWrites().map { summary ->
            QqSourceFacet(
                id = 0, key = "all", name = "全部来源图片", alias = "",
                count = summary?.imageCount ?: 0, bytes = summary?.imageBytes ?: 0,
                thumbCount = summary?.thumbCount ?: 0, thumbBytes = summary?.thumbBytes ?: 0,
                chatType = 0, latestTime = 0, accountName = "",
            )
        }
    }.map { FacetLookup(it) }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val baseId: Flow<Long?> = lookup.map { it?.facet?.id }.distinctUntilChanged()

    /** 还没找到分类时为 null */
    val scopeIds: StateFlow<QqScopeIds?> = combine(baseId, filter) { id, selected ->
        when (target.kind) {
            SourceKind.ALL -> QqScopeIds()
            SourceKind.CONVERSATION -> id?.let { QqScopeIds(conversationId = it, senderId = selected?.id) }
            SourceKind.SENDER -> id?.let { QqScopeIds(senderId = it, conversationId = selected?.id) }
        }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** 删除时判断是否共用的范围 */
    val scope: StateFlow<QqSourceScope> = filter.map { selected ->
        when (target.kind) {
            SourceKind.CONVERSATION -> QqSourceScope(groupKey = target.key, senderKey = selected?.key)
            SourceKind.SENDER -> QqSourceScope(senderKey = target.key, groupKey = selected?.key)
            SourceKind.ALL -> QqSourceScope()
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, QqSourceScope())

    /** 全部筛选项的统计 */
    private val options: StateFlow<List<QqSourceFacet>?> = baseId.flatMapLatest { id ->
        when {
            target.kind == SourceKind.ALL -> flowOf(emptyList())
            id == null -> flowOf(null)
            target.kind == SourceKind.CONVERSATION -> demo.facets(dao.observeConversationMembers(id)).calmDuringBulkWrites()
            else -> demo.facets(dao.observeSenderConversations(id)).calmDuringBulkWrites()
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** 按占用排序，可以搜索 */
    val filterOptions: StateFlow<List<QqSourceFacet>?> = combine(options, content, filterSearch) { list, kind, query ->
        val q = query.trim()
        list?.filter { option ->
            option.countOf(kind) > 0 &&
                (q.isEmpty() || option.name.contains(q, ignoreCase = true) || option.alias.contains(q, ignoreCase = true))
        }?.sortedByDescending { it.bytesOf(kind) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** 不含筛选的总量 */
    val baseFacet: StateFlow<QqSourceFacet?> = lookup.map { it?.facet }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** 筛选时取对应的一项，否则为整个分类 */
    val currentFacet: StateFlow<QqSourceFacet?> = combine(baseFacet, options, filter) { base, list, selected ->
        if (selected == null) base else list?.firstOrNull { it.id == selected.id } ?: selected
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val browseKey: Flow<BrowseKey> =
        combine(scopeIds.filterNotNull(), content, sort, settings.galleryStackVariants) { ids, kind, order, stack ->
            BrowseKey(ids, kind, order, stack)
        }.distinctUntilChanged()

    /** 操作期间关闭，结束后统一刷新 */
    private val refreshGate = RefreshGate()

    private val grid = IndexedGrid(repository.db, refreshGate)

    val photos: Flow<PagingData<GalleryTimelineItem>> = browseKey
        .flatMapLatest { key ->
            val count = (filter.value ?: lookup.value?.facet)?.totalCount ?: 0
            val query = QqScopeSql.index(key.ids, key.content, key.sort, key.stacked, count)
            val pages = grid.pages(query, key.sort, "images", "qq_image_contexts") { ids -> images.byIds(ids) }
            if (key.sort.byDate) pages.withDateHeaders(grid.counts)
            // 合并显示时按整组合计
            else pages.withSizeHeaders(grid.counts, if (key.stackedImages) StackedSize else FileSize)
        }
        .cachedIn(viewModelScope)

    val directory: StateFlow<ScrollDirectory?> = grid.directory
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // ---- 偏好 ----

    fun setSort(next: SourceSort) {
        viewModelScope.launch { settings.setQqSourceSort(next) }
    }

    fun setColumns(next: Int) {
        viewModelScope.launch { settings.setGalleryColumns(next) }
    }

    fun setContent(next: QqContent) {
        content.value = next
    }

    fun selectFilter(next: QqSourceFacet?) {
        filter.value = next
    }

    fun createSubdir(name: String) = settings.addExportSubdir(name)

    fun consumeMessage() {
        _message.value = null
    }

    // ---- 多选与看图页操作 ----

    /** 合并显示时只取代表图 */
    suspend fun allIds(): Set<Long> = grid.allIds()

    suspend fun sectionIds(section: TimelineSection): List<Long> = grid.sectionIds(section)

    /** 压缩后刷新看图快照里的一张 */
    suspend fun entity(id: Long): ImageEntity? = images.getById(id)

    /** 不足两个版本时为空 */
    suspend fun versionsOf(image: ImageEntity): List<ImageEntity> {
        val group = image.variantGroup ?: return emptyList()
        if (image.variantCount < 2 || content.value != QqContent.IMAGES || !settings.galleryStackVariants.first()) return emptyList()
        return images.familyMembers(group).takeIf { it.size >= 2 }.orEmpty()
    }

    fun share(id: Long, onReady: (ExternalViewTarget) -> Unit) {
        if (demo.blocks()) return
        viewModelScope.launch { imageFiles.prepareShare(id)?.let(onReady) }
    }

    /** 归档或取消归档，[onDone] 返回之后是否还在这里显示 */
    fun setArchived(ids: Collection<Long>, archived: Boolean, onDone: (visible: Boolean) -> Unit = {}) {
        if (ids.isEmpty() || demo.blocks()) return
        viewModelScope.launch {
            if (archived) archive.archive(ids, from = "chat") else archive.unarchive(ids, from = "chat")
            onDone(!archived || settings.archiveVisible.first())
        }
    }

    /** 批量操作的进度 */
    private val _deleteProgress = MutableStateFlow<PurgeProgress?>(null)
    val deleteProgress: StateFlow<PurgeProgress?> = _deleteProgress.asStateFlow()

    /** [notify] 为假时不提示，看图页自己显示结果 */
    fun moveToTrash(ids: Collection<Long>, notify: Boolean = true, options: PictureDeleteOptions = PictureDeleteOptions(), onDone: (Int) -> Unit = {}) {
        if (ids.isEmpty() || demo.blocks()) return
        appScope.launch {
            val result = withDeleteProgress("正在移入回收站…") { progress ->
                quarantine.quarantinePictures(ids, options, "按 QQ 来源手动删除", scope.value, onProgress = progress, from = "chat")
            }
            if (notify) _message.value = result.message()
            withContext(Dispatchers.Main) { onDone(result.selectedProcessed) }
        }
    }

    fun deletePermanently(ids: Collection<Long>, notify: Boolean = true, options: PictureDeleteOptions = PictureDeleteOptions(), onDone: (Int) -> Unit = {}) {
        if (ids.isEmpty() || demo.blocks()) return
        appScope.launch {
            val result = withDeleteProgress("正在永久删除…") { progress ->
                quarantine.deletePicturesPermanently(ids, options, scope.value, onProgress = progress, from = "chat")
            }
            if (notify) _message.value = result.message(permanent = true)
            withContext(Dispatchers.Main) { onDone(result.selectedProcessed) }
        }
    }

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

    /** 保存到相册；[alsoTrash] 为真时，只把保存成功的移入回收站。[whole] 为假时只处理保存的那个文件 */
    fun save(ids: Collection<Long>, subdir: String?, alsoTrash: Boolean, whole: Boolean = true, onDone: (saved: Int) -> Unit = {}) {
        if (ids.isEmpty() || demo.blocks()) return
        val pictures = content.value == QqContent.IMAGES
        appScope.launch {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && !imageFiles.canExportPreQ()) {
                _message.value = "保存失败：请在系统设置中授予存储权限"
                return@launch
            }
            val saved = imageFiles.exportAll(ids, subdir, from = "chat", thenTrash = alsoTrash)
            val trashed = if (alsoTrash && saved.isNotEmpty()) {
                val linked = whole && pictures && settings.galleryStackVariants.first()
                refreshGate.hold { quarantine.quarantineBatch(saved.map { it to "保存后移入回收站" }, PictureDeleteOptions(linkedVersions = linked)) }
            } else {
                0
            }
            val failed = ids.size - saved.size
            _message.value = buildString {
                append("已保存 ${saved.size} 张")
                if (alsoTrash) append("，移入回收站 $trashed 张")
                if (failed > 0) append("；$failed 张保存失败（未移入回收站）")
            }
            withContext(Dispatchers.Main) { onDone(saved.size) }
        }
    }

    // ---- 整体清理 ----

    val confirmation = MutableStateFlow<QqTrashConfirmation?>(null)
    private var countsGeneration = 0L
    val progress = repository.progress
    val repositoryMessage = repository.message

    val canTrashScope: Boolean get() = target.kind != SourceKind.ALL

    fun requestScopeTrash() {
        if (!canTrashScope || repository.progress.value != null) return
        val ids = scopeIds.value ?: return
        confirmation.value = QqTrashConfirmation(scope.value, ids, counts = null)
        refreshCounts()
    }

    /** 改变选项后重新统计 */
    fun updateScopeTrash(transform: (QqTrashConfirmation) -> QqTrashConfirmation) {
        val current = confirmation.value ?: return
        confirmation.value = transform(current).copy(counts = null)
        refreshCounts()
    }

    private fun refreshCounts() {
        val request = confirmation.value ?: return
        val generation = ++countsGeneration
        viewModelScope.launch {
            val counts = if (request.contents.isEmpty()) {
                QqSourceCounts(0, 0, 0, 0)
            } else {
                val counts = dao.queryCounts(QqScopeSql.counts(request.ids, request.contents, request.includeShared, request.before))
                if (request.linkedVersions) {
                    counts.copy(removableBytes = dao.queryBytes(QqScopeSql.linkedBytes(request.ids, request.contents, request.includeShared, request.before)))
                } else {
                    counts
                }
            }
            // 忽略过期的查询结果
            if (generation == countsGeneration && confirmation.value == request) confirmation.value = request.copy(counts = counts)
        }
    }

    fun dismissScopeTrash() {
        confirmation.value = null
    }

    fun confirmScopeTrash() {
        val request = confirmation.value ?: return
        if (request.counts == null || demo.blocks()) return
        confirmation.value = null
        repository.trash(request.scope, request.includeShared, request.linkedVersions, request.contents, request.before)
    }

    fun acknowledgeRepositoryMessage() = repository.acknowledgeMessage()

    // ---- 整体归档，含共用的图片 ----

    val archiveRequest = MutableStateFlow<QqArchiveRequest?>(null)

    /** 当前范围是否在自动归档名单里 */
    val autoArchived: StateFlow<Boolean> = combine(dao.observeAutoArchive(), scope) { entries, current ->
        entries.any { it.conversationKey == current.groupKey.orEmpty() && it.senderKey == current.senderKey.orEmpty() }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val archiveVisible: StateFlow<Boolean> = settings.archiveVisible
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun requestScopeArchive() {
        if (!canTrashScope) return
        val ids = scopeIds.value ?: return
        archiveRequest.value = QqArchiveRequest(ids, counts = null)
        viewModelScope.launch {
            val counts = archive.scopeCounts(ids)
            archiveRequest.value?.takeIf { it.ids == ids }?.let { archiveRequest.value = it.copy(counts = counts) }
        }
    }

    fun dismissScopeArchive() {
        archiveRequest.value = null
    }

    fun setScopeArchiveAuto(auto: Boolean) {
        archiveRequest.value = archiveRequest.value?.copy(auto = auto)
    }

    /** 移出名单，已归档的不变 */
    fun stopAutoArchive() {
        val current = scope.value
        appScope.launch {
            dao.removeAutoArchive(current.groupKey.orEmpty(), current.senderKey.orEmpty())
            _message.value = "已停止自动归档，已归档的图不变"
        }
    }

    /** [label] 是名单里显示的名称 */
    fun confirmScopeArchive(label: String) {
        val request = archiveRequest.value ?: return
        if (request.counts == null || demo.blocks()) return
        archiveRequest.value = null
        val current = scope.value
        appScope.launch {
            if (request.auto) {
                dao.addAutoArchive(QqAutoArchiveEntity(current.groupKey.orEmpty(), current.senderKey.orEmpty(), label, System.currentTimeMillis()))
            }
            val done = withDeleteProgress("正在归档…") { progress -> archive.archiveScope(request.ids, progress) }
            _message.value = when {
                done == 0 && request.auto -> "以后这里的新图会自动归档"
                else -> "已归档 ${formatCountExact(done)} 张" +
                    (if (settings.archiveVisible.first()) "，不会被清理" else "，不会被清理，之后只在「图库 → 归档」里显示") +
                    (if (request.auto) "；以后的新图也会自动归档" else "")
            }
        }
    }
}

/** [counts] 为 null 时正在统计；[auto] 为真时以后的新图也自动归档 */
data class QqArchiveRequest(val ids: QqScopeIds, val counts: QqArchiveCounts?, val auto: Boolean = false)

/** 删除结果，说明跳过的原因 */
internal fun removalMessage(action: String, done: Int, total: Int): String = when {
    done == 0 -> "${action.removePrefix("已")}失败：图片已归档或无法访问"
    done < total -> "$action $done 张；${total - done} 张已归档或无法访问，未处理"
    else -> "$action $done 张"
}
