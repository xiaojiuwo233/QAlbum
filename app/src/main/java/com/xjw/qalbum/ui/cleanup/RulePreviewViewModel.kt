package com.xjw.qalbum.ui.cleanup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.StatsCache
import com.xjw.qalbum.data.db.dao.RuleStats
import com.xjw.qalbum.data.paging.RefreshGate
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.domain.model.SourceSort
import com.xjw.qalbum.service.cleanup.ArchiveManager
import com.xjw.qalbum.service.cleanup.CompressionCoordinator
import com.xjw.qalbum.service.cleanup.ExternalViewTarget
import com.xjw.qalbum.service.cleanup.ImageFileManager
import com.xjw.qalbum.service.cleanup.OriginalCompressor
import com.xjw.qalbum.service.cleanup.rules.CleanupRule
import com.xjw.qalbum.service.cleanup.rules.CleanupRunner
import com.xjw.qalbum.service.cleanup.rules.RuleScope
import com.xjw.qalbum.service.cleanup.rules.RuleSql
import com.xjw.qalbum.service.cleanup.rules.SqlPart
import com.xjw.qalbum.service.demo.DemoMode
import com.xjw.qalbum.ui.common.SHARE_FAILED
import com.xjw.qalbum.ui.components.PreviewSnapshot
import com.xjw.qalbum.ui.components.ScrollDirectory
import com.xjw.qalbum.ui.gallery.GalleryTimelineItem
import com.xjw.qalbum.ui.gallery.GalleryTimelineItem.Photo
import com.xjw.qalbum.ui.gallery.GridLocator
import com.xjw.qalbum.ui.gallery.IndexedGrid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 规则预览页：列出 [ruleId] 命中的全部图片。操作在后台执行，期间网格不变，结束后统一刷新 */
class RulePreviewViewModel(
    ruleId: String,
    private val db: AppDatabase,
    private val runner: CleanupRunner,
    private val compression: CompressionCoordinator,
    compressor: OriginalCompressor,
    private val archive: ArchiveManager,
    private val imageFiles: ImageFileManager,
    private val settings: SettingsRepository,
    private val appScope: CoroutineScope,
    private val statsCache: StatsCache,
    private val demo: DemoMode,
) : ViewModel() {

    val rule: CleanupRule = CleanupRule.byId(ruleId) ?: CleanupRule.Thumbnails
    private val dao = db.cleanupRuleDao()

    /** 按今天零点计算，翻页期间不变，并与清理页共用统计缓存 */
    private val now = CleanupRule.today()

    val option: StateFlow<Int> = settings.cleanupRuleParam(rule.id)
        .map { it?.takeIf { value -> rule.option(value) != null } ?: rule.defaultOption }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, rule.defaultOption)

    private val part = option.map { rule.where(it, now) }

    val stats: StateFlow<RuleStats?> = part
        .flatMapLatest { p -> statsCache.observe(ruleStatsKey(p, rule.scope)) { dao.stats(RuleSql.stats(p, rule.scope)) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** 各规则共用 */
    val sort: StateFlow<SourceSort> = settings.cleanupRuleSort
        .stateIn(viewModelScope, SharingStarted.Eagerly, SourceSort.DATE_DESC)

    private data class Key(val part: SqlPart, val sort: SourceSort)

    /** 操作期间关闭，结束后统一刷新 */
    private val refreshGate = RefreshGate()

    private val grid = IndexedGrid(db, refreshGate)

    val photos: Flow<PagingData<GalleryTimelineItem>> = combine(part, sort) { p, order -> Key(p, order) }
        .distinctUntilChanged()
        .flatMapLatest { (part, sort) -> grid.images(RuleSql.index(part, rule.scope, sort), sort, *StatsCache.TABLES) }
        .cachedIn(viewModelScope)

    val directory: StateFlow<ScrollDirectory?> = grid.directory
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val locator = GridLocator(grid, viewModelScope, settings::setCleanupRuleSort)

    val columns: StateFlow<Int> = settings.galleryColumns
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsRepository.DEFAULT_GALLERY_COLUMNS)

    val fastScroll: StateFlow<Boolean> = settings.fastScrollEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val exportSubdirs: StateFlow<List<String>> = settings.exportSubdirs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** 本规则发起的任务 */
    val running: StateFlow<CleanupRunner.Running?> = runner.running
        .map { it?.takeIf { r -> r.ruleId == rule.id } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** 压缩后文件已替换的图片 */
    val compressedChanges: SharedFlow<Set<Long>> = compressor.changes

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    fun consumeMessage() {
        _message.value = null
    }

    init {
        // 执行期间网格不变，结束后刷新一次
        viewModelScope.launch {
            runner.running.map { it?.ruleId == rule.id }.distinctUntilChanged().collect { mine ->
                if (mine) launch { refreshGate.hold { runner.running.first { it?.ruleId != rule.id } } }
            }
        }
    }

    fun setOption(value: Int) {
        if (rule.option(value) == null) return
        appScope.launch { settings.setCleanupRuleParam(rule.id, value) }
    }

    suspend fun sectionIds(group: Long): List<Long> = grid.sectionIds(group)

    fun setSort(next: SourceSort) {
        appScope.launch { settings.setCleanupRuleSort(next) }
    }

    suspend fun allIds(): Set<Long> = grid.allIds()

    /** 所选图片的大小，口径与页面顶部的统计相同；全选时直接用统计的结果 */
    suspend fun bytesOf(ids: Collection<Long>): Long = stats.value?.takeIf { it.count == ids.size }?.bytes
        ?: ids.chunked(SQL_CHUNK).sumOf { dao.stats(RuleSql.stats(SqlPart("i.id IN (${it.joinToString(",")})"), rule.scope)).bytes }

    internal fun preview(photo: Photo): PreviewSnapshot? = grid.preview(photo)

    /** 整张图的规则连同其他版本，其余只处理选中的文件；演示模式下返回 false */
    fun trash(ids: Collection<Long>, onDone: () -> Unit = {}): Boolean {
        if (demo.blocks()) return false
        val job = runner.trash(ids, rule.title, linkedVersions = rule.scope == RuleScope.PICTURE, ruleId = rule.id)
        viewModelScope.launch {
            job?.join()
            onDone()
        }
        return true
    }

    /** 先对比再替换（见 [CompressionCoordinator]） */
    fun compress(ids: Collection<Long>) = compression.start(ids, rule.id)

    fun cancel() = runner.cancel()

    /** 归档后不再受清理影响 */
    fun archive(ids: Collection<Long>, onDone: () -> Unit) {
        if (demo.blocks()) return
        appScope.launch {
            val count = archive.archive(ids, from = "rule")
            _message.value = "已归档 $count 张，不会被清理"
            withContext(Dispatchers.Main) { onDone() }
        }
    }

    /** 操作或压缩后，[ids] 与同一张图的其他版本现在的样子，已移走或归档的为 null */
    suspend fun changes(ids: Collection<Long>): Map<Long, Photo?> = db.imageDao().withFamilies(ids.toList())
        .associate { row -> row.id to Photo(row).takeIf { !row.isArchived && row.status in listOf("active", "thumbnail_trash") } }

    fun setColumns(next: Int) {
        viewModelScope.launch { settings.setGalleryColumns(next) }
    }

    fun createSubdir(name: String) = settings.addExportSubdir(name)

    fun share(id: Long, onReady: (ExternalViewTarget) -> Unit) {
        if (demo.blocks()) return
        viewModelScope.launch { imageFiles.prepareShare(id)?.let(onReady) ?: run { _message.value = SHARE_FAILED } }
    }

    /** 保存到相册；[alsoTrash] 为真时保存后按本规则移入回收站 */
    fun save(id: Long, subdir: String?, alsoTrash: Boolean, onTrashed: () -> Unit) {
        if (demo.blocks()) return
        appScope.launch {
            val ok = imageFiles.canExport() && imageFiles.exportAll(listOf(id), subdir, from = "rule", thenTrash = alsoTrash).isNotEmpty()
            _message.value = if (ok) "已保存到相册" else "保存失败"
            if (ok && alsoTrash) trash(listOf(id), onTrashed)
        }
    }

    private companion object {
        const val SQL_CHUNK = 500
    }
}
