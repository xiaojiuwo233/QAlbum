package com.xjw.qalbum.ui.detail

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.net.Uri
import android.os.Build
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.data.repository.ImageRepository
import com.xjw.qalbum.domain.model.GallerySort
import com.xjw.qalbum.service.cleanup.ArchiveManager
import com.xjw.qalbum.service.cleanup.ImageFileManager
import com.xjw.qalbum.service.cleanup.OriginalCompressor
import com.xjw.qalbum.service.cleanup.QuarantineManager
import com.xjw.qalbum.service.cleanup.PictureDeleteOptions
import com.xjw.qalbum.service.demo.DemoMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** 看图页。时间线只取当前图前后的一段 id，滑近两端时再续；归档页的 id 少，全部取出 */
class ImageDetailViewModel(
    private val imageRepository: ImageRepository,
    private val imageFileManager: ImageFileManager,
    private val quarantineManager: QuarantineManager,
    private val archive: ArchiveManager,
    private val settings: SettingsRepository,
    compressor: OriginalCompressor,
    private val demo: DemoMode,
    private val appScope: CoroutineScope,
) : ViewModel() {

    private val _state = MutableStateFlow<ImageDetailState>(ImageDetailState.Loading)
    val state: StateFlow<ImageDetailState> = _state.asStateFlow()

    private val _toast = MutableStateFlow<String?>(null)
    val toast: StateFlow<String?> = _toast.asStateFlow()

    /** 进行中的操作，忽略重复点击 */
    private val _operationBusy = MutableStateFlow(false)
    /** 从归档页打开，只在归档的图里滑动 */
    private var archiveOnly = false
    private var sort: GallerySort = GallerySort.DATE_DESC
    /** 合并显示：每张图一页，可以切换版本 */
    private var stacked = false

    /** 已按这个参数加载过，重组时不重复加载 */
    private var loadedKey: Pair<Long, Boolean>? = null

    /** 翻页时取消还没完成的上一次加载 */
    private var selectJob: Job? = null
    private var extendJob: Job? = null
    private var headExhausted = false
    private var tailExhausted = false

    init {
        // 文件被压缩或还原后，更新当前图
        viewModelScope.launch {
            compressor.changes.collect { ids ->
                val ready = _state.value as? ImageDetailState.Ready ?: return@collect
                if (ids.none { id -> id == ready.current.id || ready.variants.any { it.id == id } }) return@collect
                val current = imageRepository.getById(ready.current.id) ?: return@collect
                val variants = ready.variants.map { variant -> if (variant.id in ids) imageRepository.getById(variant.id) ?: variant else variant }
                val latest = _state.value as? ImageDetailState.Ready ?: return@collect
                if (latest.current.id == current.id) _state.value = latest.copy(current = current, variants = variants)
            }
        }
    }

    fun load(imageId: Long, archiveOnly: Boolean = false) {
        val key = imageId to archiveOnly
        if (loadedKey == key) return
        loadedKey = key
        this.archiveOnly = archiveOnly
        headExhausted = false
        tailExhausted = false
        // 先显示从网格带来的图，再查数据库
        OpeningImage.peek(imageId)?.let { opened ->
            if (_state.value !is ImageDetailState.Ready) {
                _state.value = ImageDetailState.Ready(ids = listOf(imageId), currentIndex = 0, current = opened)
            }
        }
        viewModelScope.launch {
            val image = imageRepository.getById(imageId)
            if (image == null) {
                _state.value = ImageDetailState.NotFound
                return@launch
            }
            stacked = !archiveOnly && settings.galleryStackVariants.first()
            if (archiveOnly) {
                val ids = archive.orderedIds(settings.archiveSort.first())
                val index = ids.indexOf(imageId)
                if (index < 0) {
                    _state.value = ImageDetailState.NotFound
                    return@launch
                }
                _state.value = ImageDetailState.Ready(
                    ids = ids,
                    currentIndex = index,
                    current = image,
                )
                return@launch
            }
            // 与图库的排序一致
            sort = settings.gallerySort.first()
            // 先显示当前图，再补齐前后的 id
            _state.value = ImageDetailState.Ready(
                ids = listOf(imageId),
                currentIndex = 0,
                current = image,
                variants = familyOf(image),
            )
            val window = imageRepository.timelineWindowAround(image, sort, stacked)
            headExhausted = window.anchorIndex < ImageRepository.TIMELINE_WINDOW_RADIUS
            tailExhausted = window.ids.size - window.anchorIndex - 1 < ImageRepository.TIMELINE_WINDOW_RADIUS
            val latest = _state.value as? ImageDetailState.Ready ?: return@launch
            // 期间当前图已被删除，放弃过期的结果
            if (latest.current.id != imageId) return@launch
            _state.value = latest.copy(
                ids = window.ids,
                currentIndex = window.anchorIndex,
                totalCount = window.total.coerceAtLeast(window.ids.size),
                rankOffset = (window.rank - window.anchorIndex).coerceAtLeast(0),
            )
        }
    }

    fun select(id: Long) {
        val ready = _state.value as? ImageDetailState.Ready ?: return
        val index = ready.ids.indexOf(id)
        if (index < 0) return
        // 先停掉还在加载的那张，否则它会盖掉现在这张，删除时就删错了
        selectJob?.cancel()
        if (index == ready.currentIndex) return
        selectJob = viewModelScope.launch {
            val image = imageRepository.getById(id) ?: return@launch
            val variants = familyOf(image)
            // 期间窗口可能变过，按 id 重新定位
            val latest = _state.value as? ImageDetailState.Ready ?: return@launch
            val latestIndex = if (latest.ids.getOrNull(index) == id) index else latest.ids.indexOf(id)
            if (latestIndex < 0) return@launch
            _state.value = latest.copy(currentIndex = latestIndex, current = image, variants = variants)
            maybeExtendWindow()
        }
    }

    /** 各页按 id 加载 */
    suspend fun entityFor(id: Long): ImageEntity? = imageRepository.getById(id)

    /** 同一张图的全部版本，不足两个时为空 */
    private suspend fun familyOf(image: ImageEntity): List<ImageEntity> {
        val group = image.variantGroup ?: return emptyList()
        if (!stacked) return emptyList()
        return imageRepository.familyMembers(group).takeIf { it.size >= 2 }.orEmpty()
    }

    fun selectVariant(id: Long) {
        val ready = _state.value as? ImageDetailState.Ready ?: return
        val target = ready.variants.firstOrNull { it.id == id } ?: return
        if (target.id == ready.current.id) return
        _state.value = ready.copy(current = target)
    }

    /** 归档或取消归档。不再属于这个列表时切到下一张，没有图了回调 [onExhausted] */
    fun toggleArchive(onExhausted: () -> Unit = {}) {
        val image = (_state.value as? ImageDetailState.Ready)?.current ?: return
        if (demo.blocks()) return
        if (!_operationBusy.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                val pageId = currentPageId() ?: image.id
                val next = !image.isArchived
                if (next) archive.archive(listOf(image.id), from = "detail") else archive.unarchive(listOf(image.id), from = "detail")
                _toast.value = if (next) "已归档" else "已取消归档"
                val leaves = if (archiveOnly) !next else next && !settings.archiveVisible.first()
                if (leaves) {
                    afterRemoval(pageId, image, onExhausted)
                    return@launch
                }
                val latest = _state.value as? ImageDetailState.Ready ?: return@launch
                if (latest.current.id == image.id) {
                    fun flip(entity: ImageEntity) =
                        if (entity.id == image.id || (image.variantGroup != null && entity.variantGroup == image.variantGroup)) entity.copy(isArchived = next) else entity
                    _state.value = latest.copy(current = flip(latest.current), variants = latest.variants.map(::flip))
                }
            } finally {
                _operationBusy.value = false
            }
        }
    }

    val exportSubdirs: StateFlow<List<String>> = settings.exportSubdirs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun createSubdir(name: String) = settings.addExportSubdir(name)

    /** 在应用范围里执行，离开页面也会完成。[block] 返回真表示图已移走，随后切到下一张，没有图了回调 [onExhausted] */
    private fun operate(onExhausted: () -> Unit, block: suspend (image: ImageEntity, pageId: Long) -> Boolean) {
        val image = (_state.value as? ImageDetailState.Ready)?.current ?: return
        if (demo.blocks()) return
        if (!_operationBusy.compareAndSet(expect = false, update = true)) return
        val pageId = currentPageId() ?: image.id
        appScope.launch {
            try {
                if (block(image, pageId)) viewModelScope.launch { afterRemoval(pageId, image, onExhausted) }.join()
            } finally {
                _operationBusy.value = false
            }
        }
    }

    /** 保存到相册；[alsoTrash] 为真时随后移入回收站 */
    fun saveCurrent(subdir: String?, alsoTrash: Boolean, onExhausted: () -> Unit = {}) = operate(onExhausted) { image, pageId ->
        // Android 9 及以下需要存储权限，没有时提示原因
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && !imageFileManager.canExportPreQ()) {
            _toast.value = "保存失败：请在系统设置中授予存储权限"
            return@operate false
        }
        val saved = imageFileManager.exportAll(listOf(image.id), subdir, from = "detail", thenTrash = alsoTrash).isNotEmpty()
        if (!saved || !alsoTrash) {
            _toast.value = if (saved) "已保存到相册" else "保存失败"
            return@operate false
        }
        // 保存的是整张图的代表版本时，才连同其他版本移走
        val whole = archiveOnly || (stacked && image.id == pageId)
        val trashed = quarantineManager.quarantinePictures(
            listOf(image.id), PictureDeleteOptions(linkedVersions = whole, includeArchived = archiveOnly), "保存后移入回收站",
        ).selectedProcessed > 0
        _toast.value = if (trashed) "已保存并移入回收站" else "已保存，移入回收站失败"
        trashed
    }

    fun prepareOpenExternal(onReady: (ExternalOpenTarget?) -> Unit) {
        val image = (_state.value as? ImageDetailState.Ready)?.current ?: return
        if (demo.blocks()) return
        viewModelScope.launch {
            val target = imageFileManager.prepareExternalView(image.id)
            if (target == null) {
                _toast.value = "无法使用其他应用打开"
                onReady(null)
            } else {
                onReady(ExternalOpenTarget(target.uri, target.mimeType))
            }
        }
    }

    fun moveCurrentToTrash(options: PictureDeleteOptions = PictureDeleteOptions(), onExhausted: () -> Unit = {}) = operate(onExhausted) { image, _ ->
        val result = quarantineManager.quarantinePictures(listOf(image.id), options.copy(includeArchived = archiveOnly), "用户手动删除", from = "detail")
        _toast.value = result.message()
        result.selectedProcessed > 0
    }

    fun deleteCurrentPermanently(options: PictureDeleteOptions = PictureDeleteOptions(), onExhausted: () -> Unit = {}) = operate(onExhausted) { image, _ ->
        val result = quarantineManager.deletePicturesPermanently(listOf(image.id), options.copy(includeArchived = archiveOnly), from = "detail")
        _toast.value = result.message(permanent = true)
        result.selectedProcessed > 0
    }

    private fun currentPageId(): Long? =
        (_state.value as? ImageDetailState.Ready)?.let { it.ids.getOrNull(it.currentIndex) }

    /** 合并显示时还有其他版本就留在原位，否则切到下一张 */
    private suspend fun afterRemoval(pageId: Long, removed: ImageEntity, onExhausted: () -> Unit) {
        val group = removed.variantGroup
        if (stacked && group != null) {
            val remaining = imageRepository.familyMembers(group)
            val representative = remaining
                .filter { it.status == "active" && it.sourceType != "chatthumb" }
                .maxWithOrNull(compareBy<ImageEntity> { it.size }.thenByDescending { it.id })
            val ready = _state.value as? ImageDetailState.Ready
            val index = ready?.ids?.indexOf(pageId) ?: -1
            if (representative != null && ready != null && index >= 0) {
                val ids = ready.ids.toMutableList().also { it[index] = representative.id }
                val onPage = ready.currentIndex == index
                _state.value = ready.copy(
                    ids = ids,
                    current = if (onPage) representative else ready.current,
                    variants = if (onPage) remaining.takeIf { it.size >= 2 }.orEmpty() else ready.variants,
                )
                return
            }
        }
        advanceAfterRemoval(pageId, onExhausted)
    }

    /** 按最新的窗口移除这张图：删的是当前图就显示下一张，否则只调整位置 */
    private suspend fun advanceAfterRemoval(
        removedId: Long,
        onExhausted: () -> Unit,
    ) {
        val ready = _state.value as? ImageDetailState.Ready ?: return
        val removedIndex = ready.ids.indexOf(removedId)
        if (removedIndex < 0) return
        val newIds = ArrayList<Long>(ready.ids.size - 1).apply {
            addAll(ready.ids.subList(0, removedIndex))
            addAll(ready.ids.subList(removedIndex + 1, ready.ids.size))
        }
        if (newIds.isEmpty()) {
            onExhausted()
            return
        }
        val newIndex = when {
            ready.currentIndex == removedIndex -> removedIndex.coerceAtMost(newIds.size - 1)
            ready.currentIndex > removedIndex -> ready.currentIndex - 1
            else -> ready.currentIndex
        }
        val image = if (ready.currentIndex == removedIndex) {
            imageRepository.getById(newIds[newIndex]) ?: run {
                onExhausted()
                return
            }
        } else {
            ready.current
        }
        val variants = if (ready.currentIndex == removedIndex) familyOf(image) else ready.variants
        _state.value = ready.copy(
            ids = newIds,
            currentIndex = newIndex,
            current = image,
            variants = variants,
            totalCount = (ready.totalCount - 1).coerceAtLeast(1),
        )
        maybeExtendWindow()
    }

    /** 滑近两端时再取一段 id，归档页不需要 */
    private fun maybeExtendWindow() {
        if (archiveOnly) return
        if (extendJob?.isActive == true) return
        val ready = _state.value as? ImageDetailState.Ready ?: return
        val nearHead = !headExhausted && ready.currentIndex < EXTEND_THRESHOLD
        val nearTail = !tailExhausted && ready.ids.size - ready.currentIndex - 1 < EXTEND_THRESHOLD
        if (!nearHead && !nearTail) return
        extendJob = viewModelScope.launch {
            if (nearHead) extendHead()
            if (nearTail) extendTail()
        }
    }

    private suspend fun extendHead() {
        val ready = _state.value as? ImageDetailState.Ready ?: return
        val headId = ready.ids.firstOrNull() ?: return
        val anchor = imageRepository.getById(headId) ?: return
        val page = imageRepository.timelineIdsBefore(anchor, sort, EXTEND_PAGE, stacked)
        if (page.isEmpty()) {
            headExhausted = true
            return
        }
        val latest = _state.value as? ImageDetailState.Ready ?: return
        // 期间窗口已变，放弃这次结果
        if (latest.ids.firstOrNull() != headId) return
        if (page.size < EXTEND_PAGE) headExhausted = true
        _state.value = latest.copy(
            ids = ArrayList<Long>(page.size + latest.ids.size).apply {
                addAll(page)
                addAll(latest.ids)
            },
            currentIndex = latest.currentIndex + page.size,
            rankOffset = (latest.rankOffset - page.size).coerceAtLeast(0),
        )
    }

    private suspend fun extendTail() {
        val ready = _state.value as? ImageDetailState.Ready ?: return
        val tailId = ready.ids.lastOrNull() ?: return
        val anchor = imageRepository.getById(tailId) ?: return
        val page = imageRepository.timelineIdsAfter(anchor, sort, EXTEND_PAGE, stacked)
        if (page.isEmpty()) {
            tailExhausted = true
            return
        }
        val latest = _state.value as? ImageDetailState.Ready ?: return
        if (latest.ids.lastOrNull() != tailId) return
        if (page.size < EXTEND_PAGE) tailExhausted = true
        _state.value = latest.copy(ids = latest.ids + page)
    }

    fun consumeToast() {
        _toast.value = null
    }

    companion object {
        /** 离两端不足这么多时续取 */
        private const val EXTEND_THRESHOLD = 100

        private const val EXTEND_PAGE = ImageRepository.TIMELINE_WINDOW_RADIUS
    }
}

sealed class ImageDetailState {
    data object Loading : ImageDetailState()
    data object NotFound : ImageDetailState()

    /** [ids] 是当前的一段，[rankOffset] 是它在完整时间线里的起点，[totalCount] 是总数；后两者只用于显示，可能有少量出入 */
    data class Ready(
        val ids: List<Long>,
        val currentIndex: Int,
        val current: ImageEntity,
        val totalCount: Int = ids.size,
        val rankOffset: Int = 0,
        /** 同一张图的全部版本，[current] 是正在显示的 */
        val variants: List<ImageEntity> = emptyList(),
    ) : ImageDetailState()
}

data class ExternalOpenTarget(
    val uri: Uri,
    val mimeType: String,
)
