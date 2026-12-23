package com.xjw.qalbum.ui.gallery

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.insertSeparators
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
import com.xjw.qalbum.domain.model.dayKey
import com.xjw.qalbum.ui.components.ScrollDirectory
import com.xjw.qalbum.ui.gallery.GalleryTimelineItem.Header
import com.xjw.qalbum.ui.gallery.GalleryTimelineItem.Photo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 网格里的一项 */
sealed class GalleryTimelineItem {
    /** 分组标题，[key] 唯一且稳定 */
    data class Header(val key: String, val label: String, val section: TimelineSection) : GalleryTimelineItem()

    /** [tag] 由页面附带，网格不读取 */
    data class Photo(val image: ImageEntity, val tag: Any? = null) : GalleryTimelineItem()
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
    private class Shown(val index: GridIndex, val sort: SourceSort)

    /** 网格正在使用的清单，还没查出来时为 null */
    private val shown = MutableStateFlow<Shown?>(null)

    val directory: Flow<ScrollDirectory?> = shown.map { grid ->
        grid?.run { if (sort.byDate) dateDirectory(index.counts) else sizeDirectory(index.counts, sizes) }
    }

    /** 图片的网格；[stacked] 为合并显示，大小按整组合计 */
    fun images(query: SupportSQLiteQuery, sort: SourceSort, vararg tables: String, stacked: Boolean = false): Flow<PagingData<GalleryTimelineItem>> =
        items(query, sort, *tables, sizeOf = { if (stacked) it.image.variantBytes else it.image.size }) { ids ->
            db.imageDao().getAnyByIds(ids).associateBy({ it.id }, ::Photo)
        }

    /**
     * [tables] 有变化时重新查询，[rows] 按 id 取一页。[timeOf] 与 [sizeOf] 给出分组用的时间与大小，须与 [query] 的排序一致；
     * [note] 附在日期标题后面
     */
    fun items(
        query: SupportSQLiteQuery, sort: SourceSort, vararg tables: String,
        note: (Photo) -> String? = { null },
        timeOf: (Photo) -> Long = { it.image.mtime },
        sizeOf: (Photo) -> Long = { it.image.size },
        rows: suspend (List<Long>) -> Map<Long, Photo>,
    ): Flow<PagingData<GalleryTimelineItem>> = channelFlow {
        shown.value = null
        val listing = Mutex()
        var index: GridIndex? = null
        var source: GridPagingSource<Photo>? = null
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
            PagingConfig(pageSize = 60, prefetchDistance = 180, initialLoadSize = 180, enablePlaceholders = true, jumpThreshold = 600),
        ) {
            GridPagingSource(
                index = {
                    listing.withLock {
                        index ?: db.gridIndex(query) { groupOf(it, sort) }.also {
                            index = it
                            shown.value = Shown(it, sort)
                        }
                    }
                },
                rows = rows,
            ).also { source = it }
        }.flow.collect { send(it.withHeaders(sort, note, if (sort.byDate) timeOf else sizeOf)) }
    }

    suspend fun allIds(): Set<Long> = withContext(Dispatchers.Default) { current().ids.toHashSet() }

    suspend fun sectionIds(section: TimelineSection): List<Long> = current().idsIn(
        when (section) {
            is TimelineSection.Day -> dayKey(section.from)
            is TimelineSection.Size -> sizes.bucketOf(section.low)
        },
    )

    private suspend fun current(): GridIndex = shown.filterNotNull().first().index

    /** 分组键与范围 */
    private fun groupOf(value: Long, sort: SourceSort): Pair<Long, TimelineSection> =
        if (sort.byDate) dayGroup(value) else sizes.bucketOf(value).let { it to sizes.sectionOf(it) }

    /** 每个分组前插入标题 */
    private fun PagingData<Photo>.withHeaders(sort: SourceSort, note: (Photo) -> String?, valueOf: (Photo) -> Long): PagingData<GalleryTimelineItem> {
        // 相邻的图多在同一组，记住上一组
        var group: Pair<Long, TimelineSection>? = null
        return insertSeparators { before: Photo?, after: Photo? ->
            if (after == null) return@insertSeparators null
            val value = valueOf(after)
            val (key, section) = group?.takeIf { value in it.second } ?: groupOf(value, sort).also { group = it }
            if (before != null && valueOf(before) in section) return@insertSeparators null
            val count = shown.value?.index?.counts?.get(key)?.let { "（$it）" }.orEmpty()
            if (sort.byDate) Header(dayHeaderKey(key), dayLabel(value) + count + note(after)?.let { "· $it" }.orEmpty(), section)
            else Header(sizeHeaderKey(key), sizes.labelOf(key) + count, section)
        }
    }

    private companion object {
        const val SETTLE_MS = 300L
    }
}
