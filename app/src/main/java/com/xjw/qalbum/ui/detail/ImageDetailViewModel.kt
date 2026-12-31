package com.xjw.qalbum.ui.detail

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.ArchiveSql
import com.xjw.qalbum.data.db.TimelineSql
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.data.paging.ids
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.service.cleanup.ArchiveManager
import com.xjw.qalbum.service.cleanup.CompressionCoordinator
import com.xjw.qalbum.service.cleanup.ExternalViewTarget
import com.xjw.qalbum.service.cleanup.ImageFileManager
import com.xjw.qalbum.service.cleanup.OriginalCompressor
import com.xjw.qalbum.service.cleanup.PictureDeleteOptions
import com.xjw.qalbum.service.cleanup.QuarantineManager
import com.xjw.qalbum.service.demo.DemoMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** 看图页。左右滑动的顺序是打开时网格的顺序，之后只随操作去掉或替换 */
class ImageDetailViewModel(
    private val db: AppDatabase,
    private val imageFileManager: ImageFileManager,
    private val quarantineManager: QuarantineManager,
    private val archive: ArchiveManager,
    private val settings: SettingsRepository,
    compressor: OriginalCompressor,
    private val compression: CompressionCoordinator,
    private val demo: DemoMode,
    private val appScope: CoroutineScope,
) : ViewModel() {
    private val images = db.imageDao()

    private val _state = MutableStateFlow<ImageDetailState>(ImageDetailState.Loading)
    val state: StateFlow<ImageDetailState> = _state.asStateFlow()

    private val _toast = MutableStateFlow<String?>(null)
    val toast: StateFlow<String?> = _toast.asStateFlow()

    /** 进行中的操作，忽略重复点击 */
    private val operating = AtomicBoolean()

    /** 从归档页打开，只在归档的图里滑动 */
    private var archiveOnly = false

    /** 合并显示：每张图一页，可以切换版本 */
    private var stacked = false

    /** 重组时不重复加载 */
    private var loaded = false

    /** 翻页时取消还没完成的上一次加载 */
    private var selectJob: Job? = null

    init {
        // 文件被压缩或还原后，更新当前图
        viewModelScope.launch {
            compressor.changes.collect { changed ->
                val ready = _state.value as? ImageDetailState.Ready ?: return@collect
                if (ready.current.id in changed || ready.variants.any { it.id in changed }) show(ready.ids)
            }
        }
    }

    fun load(imageId: Long, archiveOnly: Boolean = false) {
        if (loaded) return
        loaded = true
        this.archiveOnly = archiveOnly
        // 先显示从网格带来的图，再查数据库
        OpeningImage.peek(imageId)?.let { _state.value = ImageDetailState.Ready(listOf(imageId), 0, it) }
        viewModelScope.launch {
            val image = images.getById(imageId)
            if (image == null) {
                _state.value = ImageDetailState.NotFound
                return@launch
            }
            stacked = !archiveOnly && settings.galleryStackVariants.first()
            _state.value = ImageDetailState.Ready(listOf(imageId), 0, image, familyOf(image))
            val ids = db.ids(
                if (archiveOnly) ArchiveSql.index(archive.pageStatuses.first(), settings.archiveSort.first())
                else TimelineSql.index(settings.gallerySort.first().order, stacked),
            )
            val index = ids.indexOf(imageId)
            val latest = _state.value as? ImageDetailState.Ready ?: return@launch
            if (index >= 0) _state.value = latest.copy(ids = ids, currentIndex = index)
        }
    }

    fun select(id: Long) {
        val ready = _state.value as? ImageDetailState.Ready ?: return
        // 先停掉还在加载的那张，否则它会盖掉现在这张，删除时就删错了
        selectJob?.cancel()
        if (ready.pageId == id) return
        selectJob = viewModelScope.launch {
            val image = images.getById(id) ?: return@launch
            val variants = familyOf(image)
            // 期间清单可能变过，按 id 重新定位
            val latest = _state.value as? ImageDetailState.Ready ?: return@launch
            val index = latest.ids.indexOf(id)
            if (index >= 0) _state.value = latest.copy(currentIndex = index, current = image, variants = variants)
        }
    }

    /** 各页按 id 加载 */
    suspend fun entityFor(id: Long): ImageEntity? = images.getById(id)

    /** 同一张图的全部版本，不足两个时为空 */
    private suspend fun familyOf(image: ImageEntity): List<ImageEntity> {
        val group = image.variantGroup ?: return emptyList()
        return if (stacked) images.familyMembers(group).takeIf { it.size >= 2 }.orEmpty() else emptyList()
    }

    fun selectVariant(id: Long) {
        val ready = _state.value as? ImageDetailState.Ready ?: return
        ready.variants.firstOrNull { it.id == id }?.let { _state.value = ready.copy(current = it) }
    }

    // ---- 操作 ----

    val exportSubdirs: StateFlow<List<String>> = settings.exportSubdirs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun createSubdir(name: String) = settings.addExportSubdir(name)

    /** 屏幕上的这张；刚翻页时等它加载完 */
    private suspend fun currentPage(): ImageDetailState.Ready? {
        selectJob?.join()
        return _state.value as? ImageDetailState.Ready
    }

    /** 在应用范围里执行，离开页面也会完成。随后更新清单，没有图了回调 [onExhausted] */
    private fun operate(onExhausted: () -> Unit, block: suspend (image: ImageEntity, pageId: Long) -> Unit) {
        if (demo.blocks() || !operating.compareAndSet(false, true)) return
        appScope.launch {
            try {
                val page = withContext(Dispatchers.Main) { currentPage() } ?: return@launch
                val image = page.current
                val family = image.variantGroup?.let { images.getByFamilies(listOf(it)) }.orEmpty().map { it.id }
                block(image, page.pageId)
                viewModelScope.launch { afterOperation(family.toSet() + image.id, onExhausted) }.join()
            } finally {
                operating.set(false)
            }
        }
    }

    /** 归档或取消归档 */
    fun toggleArchive(onExhausted: () -> Unit = {}) = operate(onExhausted) { image, _ ->
        if (image.isArchived) archive.unarchive(listOf(image.id), from = "detail") else archive.archive(listOf(image.id), from = "detail")
        _toast.value = if (image.isArchived) "已取消归档" else "已归档"
    }

    /** 保存到相册；[alsoTrash] 为真时随后移入回收站 */
    fun saveCurrent(subdir: String?, alsoTrash: Boolean, onExhausted: () -> Unit = {}) = operate(onExhausted) { image, pageId ->
        if (!imageFileManager.canExport()) {
            _toast.value = "保存失败：请在系统设置中授予存储权限"
            return@operate
        }
        val saved = imageFileManager.exportAll(listOf(image.id), subdir, from = "detail", thenTrash = alsoTrash).isNotEmpty()
        if (!saved || !alsoTrash) {
            _toast.value = if (saved) "已保存到相册" else "保存失败"
            return@operate
        }
        // 保存的是整张图的代表版本时，才连同其他版本移走
        val whole = archiveOnly || (stacked && image.id == pageId)
        val trashed = quarantineManager.quarantinePictures(
            listOf(image.id), PictureDeleteOptions(linkedVersions = whole, includeShared = true, includeArchived = archiveOnly), "保存后移入回收站",
        )
        _toast.value = if (trashed.selectedProcessed > 0) "已保存并移入回收站" else "已保存，${trashed.message()}"
    }

    fun moveCurrentToTrash(options: PictureDeleteOptions = PictureDeleteOptions(), onExhausted: () -> Unit = {}) = operate(onExhausted) { image, _ ->
        _toast.value = quarantineManager
            .quarantinePictures(listOf(image.id), options.copy(includeArchived = archiveOnly), "用户手动删除", from = "detail").message(withFiles = true)
    }

    fun deleteCurrentPermanently(options: PictureDeleteOptions = PictureDeleteOptions(), onExhausted: () -> Unit = {}) = operate(onExhausted) { image, _ ->
        _toast.value = quarantineManager
            .deletePicturesPermanently(listOf(image.id), options.copy(includeArchived = archiveOnly), from = "detail").message(permanent = true, withFiles = true)
    }

    fun compress() {
        viewModelScope.launch { currentPage()?.let { compression.start(listOf(it.current.id)) } }
    }

    fun prepareOpenExternal(onReady: (ExternalViewTarget) -> Unit) {
        if (demo.blocks()) return
        viewModelScope.launch {
            val target = currentPage()?.let { imageFileManager.prepareExternalView(it.current.id) }
            if (target == null) _toast.value = "无法使用其他应用打开" else onReady(target)
        }
    }

    /** 操作涉及 [family] 这几个版本，把不再列出的去掉；每张图只占一页时，换成这张图现在的代表版本 */
    private suspend fun afterOperation(family: Set<Long>, onExhausted: () -> Unit) {
        val before = (_state.value as? ImageDetailState.Ready)?.ids ?: return
        val rows = images.getAnyByIds(family.toList())
        val statuses = archive.pageStatuses.first()
        val listed = when {
            // 与 ArchiveSql 的取法相同
            archiveOnly -> rows.filter { it.isArchived && it.status in statuses }
                .sortedWith(compareBy({ it.sourceType == "chatthumb" }, { -it.size }, { it.id })).take(1)
            stacked -> rows.filter { it.status == "active" && !it.variantHidden }
            else -> rows.filter { it.status == "active" }
        }.map { it.id }
        val gone = family.filter { it !in listed && before.indexOf(it) >= 0 }
        val replacement = listed.firstOrNull().takeIf { stacked || archiveOnly }
        val ids = when {
            gone.isEmpty() -> before
            replacement != null -> withContext(Dispatchers.Default) { before.map { if (it in gone) replacement else it } }
            else -> withContext(Dispatchers.Default) { before.filterNot(gone::contains) }
        }
        if (ids.isEmpty()) onExhausted() else show(ids, if (replacement == null) gone else emptyList())
    }

    /** 换成 [ids]（比原来少了 [removed]）并重新读取当前图：还在就停在原来的版本，不在了到下一张 */
    private suspend fun show(ids: List<Long>, removed: List<Long> = emptyList()) {
        do {
            val latest = _state.value as? ImageDetailState.Ready ?: return
            val shift = removed.count { latest.ids.indexOf(it) in 0 until latest.currentIndex }
            val index = (latest.currentIndex - shift).coerceAtMost(ids.lastIndex)
            val image = images.getById(ids[index]) ?: return
            val variants = familyOf(image)
            val current = variants.firstOrNull { it.id == latest.current.id } ?: image
            // 期间翻过页就重新定位
        } while (!_state.compareAndSet(latest, ImageDetailState.Ready(ids, index, current, variants)))
    }

    fun consumeToast() {
        _toast.value = null
    }
}

sealed class ImageDetailState {
    data object Loading : ImageDetailState()
    data object NotFound : ImageDetailState()

    /** [current] 是正在显示的版本，[variants] 是同一张图的全部版本 */
    data class Ready(
        val ids: List<Long>,
        val currentIndex: Int,
        val current: ImageEntity,
        val variants: List<ImageEntity> = emptyList(),
    ) : ImageDetailState() {
        /** 当前页的 id，合并显示时是代表版本 */
        val pageId: Long get() = ids[currentIndex]
    }
}
