package com.xjw.qalbum.ui.gallery

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import androidx.sqlite.db.SupportSQLiteQuery
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.data.paging.BulkWrites
import com.xjw.qalbum.data.paging.GridIndex
import com.xjw.qalbum.data.paging.GridPagingSource
import com.xjw.qalbum.data.paging.RefreshGate
import com.xjw.qalbum.data.paging.gridIndex
import com.xjw.qalbum.domain.model.SourceSort
import com.xjw.qalbum.domain.model.TimelineSection
import com.xjw.qalbum.domain.model.dayGroup
import com.xjw.qalbum.ui.components.PreviewSnapshot
import com.xjw.qalbum.ui.components.ScrollDirectory
import com.xjw.qalbum.ui.gallery.GalleryTimelineItem.Header
import com.xjw.qalbum.ui.gallery.GalleryTimelineItem.Photo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 网格里的一项 */
sealed class GalleryTimelineItem {
    /** 分组标题，[group] 是分组键 */
    data class Header(val group: Long, val label: String) : GalleryTimelineItem()

    /** [tag] 由页面附带，网格不读取 */
    data class Photo(val image: ImageEntity, val tag: Any? = null) : GalleryTimelineItem()
}

/** 一次定位：图片 [id] 在换过排序的网格里的位置，网格是空的时为 -1。标出来以后调用 [finish] 结束 */
class Located(val id: Long, val position: Int, val finish: () -> Unit) {
    /** 网格已经换过排序，这张图也加载好了 */
    fun isIn(items: List<GalleryTimelineItem?>): Boolean = position < 0 || (items.getOrNull(position) as? Photo)?.image?.id == id
}

/**
 * 各网格共用的数据流：先查出整份有序清单（见 [GridIndex]），翻页、快速跳转、分组标题与全选都用它，表有变化才重查。
 * 批量操作（[gate]）与批量写入（[BulkWrites]）期间先用着旧的，结束后统一刷新
 */
internal class IndexedGrid(
    private val db: AppDatabase,
    private val gate: RefreshGate,
    private val sizes: SizeBucketing = ImageSizeBuckets,
) {
    private class Shown(val index: GridIndex, val sort: SourceSort, val rows: suspend (List<Long>) -> Map<Long, Photo>)

    /** 网格正在使用的清单，还没查出来时为 null */
    private val shown = MutableStateFlow<Shown?>(null)

    val directory: Flow<ScrollDirectory?> = shown.map { grid ->
        grid?.run { if (sort.byDate) dateDirectory(index.counts) else sizeDirectory(index.counts, sizes) }
    }

    /** 换成 [sort] 后停在图片 [id] 上，已经不在时停在 [position] 处 */
    private data class Target(val id: Long, val sort: SourceSort, val position: Int)

    private val target = MutableStateFlow<Target?>(null)

    /** 定位前的排序与图片，换了别的排序或筛选后为 null */
    private val origin = MutableStateFlow<Target?>(null)

    /** 正在定位，从开始到标出来 */
    val locating: Boolean get() = target.value != null

    val canReturn: Flow<Boolean> = origin.map { it != null }

    /** 按新排序查出清单之前为 null */
    val located: Flow<Located?> = combine(target, shown) { target, grid ->
        if (target == null || grid?.sort != target.sort) return@combine null
        val id = grid.index.closest(target)
        Located(id, grid.index.positionOf(id)) { this.target.compareAndSet(target, null) }
    }

    private fun GridIndex.closest(target: Target): Long =
        if (size == 0 || positionOf(target.id) >= 0) target.id else idAt(target.position.coerceIn(0, size - 1))

    /** 定位到图片 [id]，在页面换成从新到旧（[SourceSort.DATE_DESC]）之前调用 */
    fun locate(id: Long) {
        origin.value = shown.value?.let { Target(id, it.sort, it.index.positionOf(id)) }
        target.value = Target(id, SourceSort.DATE_DESC, position = 0)
    }

    /** 回到定位前的图片，在页面换成返回的排序之前调用 */
    fun goBack(): SourceSort? {
        target.value = origin.value ?: return null
        origin.value = null
        return target.value?.sort
    }

    fun forgetOrigin() {
        origin.value = null
    }

    /** 网格 [pages] 不在屏幕上时，先加载好定位的那一页，再显示时第一帧就有这张图 */
    suspend fun awaitLocated(pages: Flow<PagingData<GalleryTimelineItem>>) = coroutineScope {
        val presenter = object : PagingDataPresenter<GalleryTimelineItem>() {
            override suspend fun presentPagingDataEvent(event: PagingDataEvent<GalleryTimelineItem>) = Unit
        }
        val loading = launch { pages.collectLatest(presenter::collectFrom) }
        combine(located, presenter.onPagesUpdatedFlow.onStart { emit(Unit) }) { at, _ -> at?.isIn(presenter.snapshot()) == true }.first { it }
        loading.cancel()
    }

    /** 图片的网格 */
    fun images(query: SupportSQLiteQuery, sort: SourceSort, vararg tables: String): Flow<PagingData<GalleryTimelineItem>> =
        items(query, sort, *tables) { ids -> db.imageDao().getAnyByIds(ids).associateBy({ it.id }) { Photo(it) } }

    /** [tables] 有变化时重新查询，[rows] 按 id 取一页，[note] 附在日期标题后面 */
    fun items(
        query: SupportSQLiteQuery, sort: SourceSort, vararg tables: String,
        note: (Photo) -> String? = { null },
        rows: suspend (List<Long>) -> Map<Long, Photo>,
    ): Flow<PagingData<GalleryTimelineItem>> = channelFlow {
        shown.value = null
        // 不是定位引起的
        if (target.value?.sort != sort) origin.value = null
        val listing = Mutex()
        var index: GridIndex? = null
        var source: GridPagingSource<GalleryTimelineItem>? = null
        launch {
            db.invalidationTracker.createFlow(*tables, emitInitialState = false).conflate().collect {
                gate.awaitOpen()
                BulkWrites.awaitIdle()
                // 正在查的这次先显示一会儿，否则写入频繁时一直是空的
                val busy = listing.isLocked
                listing.withLock { index = null }
                if (busy) delay(SETTLE_MS)
                source?.invalidate()
            }
        }
        Pager(
            // 开启占位，快速滚动条可以拖到任意位置；跳得远时直接在目标位置重新加载
            PagingConfig(pageSize = 60, prefetchDistance = 180, initialLoadSize = FIRST_LOAD, enablePlaceholders = true, jumpThreshold = 600),
        ) {
            GridPagingSource<GalleryTimelineItem>(
                index = {
                    listing.withLock {
                        index ?: db.gridIndex(query) { groupOf(it, sort) }.also {
                            index = it
                            shown.value = Shown(it, sort, rows)
                        }
                    }
                },
                page = { index, positions ->
                    val found = rows(positions.map(index::idAt).distinct())
                    // 标题只看清单里的位置：批量操作期间清单不变，内容却可能已经变了
                    positions.mapNotNull { at ->
                        val photo = found[index.idAt(at)]
                        val group = index.headerAt(at) ?: return@mapNotNull photo
                        val title = groupTitle(if (sort.byDate) dayLabel(group) else sizes.labelOf(group), index.counts.getValue(group))
                        Header(group, title + (if (sort.byDate) photo?.let(note)?.let { "· $it" } else null).orEmpty())
                    }
                },
                // 定位时从这张图附近开始加载
                start = { index ->
                    val position = target.value?.takeIf { it.sort == sort }?.let { index.positionOf(index.closest(it)) } ?: 0
                    (position - FIRST_LOAD / 2).coerceAtLeast(0)
                },
            ).also { source = it }
        }.flow.collect { send(it) }
    }

    /** 点开 [photo] 时的看图清单，这张刚好已移走时为 null */
    fun preview(photo: Photo): PreviewSnapshot? =
        shown.value?.run { PreviewSnapshot(index.ids, photo, rows) }?.takeIf { it.start >= 0 }

    suspend fun allIds(): Set<Long> = withContext(Dispatchers.Default) { current().ids.toHashSet() }

    suspend fun sectionIds(group: Long): List<Long> = current().idsIn(group)

    private suspend fun current(): GridIndex = shown.filterNotNull().first().index

    /** 分组键与范围 */
    private fun groupOf(value: Long, sort: SourceSort): Pair<Long, TimelineSection> =
        if (sort.byDate) dayGroup(value) else sizes.bucketOf(value).let { it to sizes.sectionOf(it) }

    private companion object {
        const val FIRST_LOAD = 180
        const val SETTLE_MS = 300L
    }
}
