package com.xjw.qalbum.ui.cleanup

import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.StatsCache
import com.xjw.qalbum.data.db.dao.RuleStats
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.data.paging.RefreshGate
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.domain.model.SourceSort
import com.xjw.qalbum.domain.model.TimelineSection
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
import com.xjw.qalbum.ui.components.ScrollDirectory
import com.xjw.qalbum.ui.gallery.FileSize
import com.xjw.qalbum.ui.gallery.GalleryTimelineItem
import com.xjw.qalbum.ui.gallery.IndexedGrid
import com.xjw.qalbum.ui.gallery.StackedSize
import com.xjw.qalbum.ui.gallery.withDateHeaders
import com.xjw.qalbum.ui.gallery.withSizeHeaders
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
        .flatMapLatest { (part, sort) ->
            val pages = grid.pages(RuleSql.index(part, rule.scope, sort), sort, *StatsCache.TABLES) { ids ->
                db.imageDao().getAnyByIds(ids).associateBy { it.id }
            }
            if (sort.byDate) pages.withDateHeaders(grid.counts)
            // 整张图的规则按整组合计分组
            else pages.withSizeHeaders(grid.counts, if (rule.scope == RuleScope.PICTURE) StackedSize else FileSize)
        }
        .cachedIn(viewModelScope)

    val directory: StateFlow<ScrollDirectory?> = grid.directory
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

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

    suspend fun sectionIds(section: TimelineSection): List<Long> = grid.sectionIds(section)

    fun setSort(next: SourceSort) {
        appScope.launch { settings.setCleanupRuleSort(next) }
    }

    suspend fun allIds(): Set<Long> = grid.allIds()

    /** 整张图的规则连同其他版本，其余只处理选中的文件；演示模式下返回 false */
    fun trash(ids: Collection<Long>): Boolean {
        if (demo.blocks()) return false
        runner.trash(ids, rule.title, linkedVersions = rule.scope == RuleScope.PICTURE, ruleId = rule.id)
        return true
    }

    /** 先对比再替换（见 [CompressionCoordinator]） */
    fun compress(ids: Collection<Long>) = compression.start(ids, rule.id)

    fun cancel() = runner.cancel()

    /** 归档后不再受清理影响；演示模式下返回 false */
    fun archive(ids: Collection<Long>, onDone: () -> Unit = {}): Boolean {
        if (demo.blocks()) return false
        appScope.launch {
            val count = archive.archive(ids, from = "rule")
            _message.value = "已归档 $count 张，不会被清理"
            withContext(Dispatchers.Main) { onDone() }
        }
        return true
    }

    /** 压缩后刷新看图快照里的一张 */
    suspend fun entity(id: Long): ImageEntity? = db.imageDao().getById(id)

    fun setColumns(next: Int) {
        viewModelScope.launch { settings.setGalleryColumns(next) }
    }

    fun createSubdir(name: String) = settings.addExportSubdir(name)

    fun share(id: Long, onReady: (ExternalViewTarget) -> Unit) {
        if (demo.blocks()) return
        viewModelScope.launch { imageFiles.prepareShare(id)?.let(onReady) }
    }

    /** 保存到相册；[alsoTrash] 为真时保存后按本规则移入回收站 */
    fun save(id: Long, subdir: String?, alsoTrash: Boolean, onTrashed: () -> Unit) {
        if (demo.blocks()) return
        appScope.launch {
            val ok = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q || imageFiles.canExportPreQ()) &&
                imageFiles.exportAll(listOf(id), subdir, from = "rule", thenTrash = alsoTrash).isNotEmpty()
            _message.value = if (ok) "已保存到相册" else "保存失败"
            if (ok && alsoTrash && trash(listOf(id))) withContext(Dispatchers.Main) { onTrashed() }
        }
    }
}
