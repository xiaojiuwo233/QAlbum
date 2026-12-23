package com.xjw.qalbum.ui.gallery

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteQuery
import com.xjw.qalbum.data.paging.GridIndex
import com.xjw.qalbum.data.paging.GridPagingSource
import com.xjw.qalbum.data.paging.RefreshGate
import com.xjw.qalbum.data.paging.gridIndex
import com.xjw.qalbum.data.repository.ImageRepository
import com.xjw.qalbum.domain.model.SourceSort
import com.xjw.qalbum.domain.model.TimelineSection
import com.xjw.qalbum.domain.model.dayGroup
import com.xjw.qalbum.domain.model.dayKey
import com.xjw.qalbum.ui.components.ScrollDirectory
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** 条件复杂的网格共用的数据流：每次刷新查一遍有序清单（见 [GridIndex]）。图库的查询只读索引，不走这里 */
internal class IndexedGrid(
    private val db: RoomDatabase,
    private val gate: RefreshGate,
    private val sizes: SizeBucketing = ImageSizeBuckets,
) {
    private class Shown(val index: GridIndex, val sort: SourceSort)

    /** 网格正在使用的清单，还没查出来时为 null */
    private val shown = MutableStateFlow<Shown?>(null)

    val counts: Flow<Map<Long, Int>?> = shown.map { it?.index?.counts }

    val directory: Flow<ScrollDirectory?> = shown.map { grid ->
        grid?.run {
            if (sort.byDate) dateDirectory(index.counts, ascending = !sort.descending)
            else sizeDirectory(index.counts, ascending = !sort.descending, buckets = sizes)
        }
    }

    /** [tables] 有变化时重新查询，[rows] 按 id 取一页的整行 */
    fun <T : Any> pages(
        query: SupportSQLiteQuery, sort: SourceSort, vararg tables: String, rows: suspend (List<Long>) -> Map<Long, T>,
    ): Flow<PagingData<T>> {
        shown.value = null
        return Pager(
            // 开启占位，快速滚动条可以拖到任意位置
            PagingConfig(
                pageSize = 60, prefetchDistance = 120, initialLoadSize = 180,
                enablePlaceholders = true, jumpThreshold = ImageRepository.JUMP_THRESHOLD,
            ),
            pagingSourceFactory = gate.gated {
                GridPagingSource(
                    db, arrayOf(*tables),
                    index = { db.gridIndex(query) { groupOf(it, sort) }.also { shown.value = Shown(it, sort) } },
                    rows = rows,
                )
            },
        ).flow
    }

    suspend fun allIds(): Set<Long> = current().ids.toHashSet()

    suspend fun sectionIds(section: TimelineSection): List<Long> = current().idsIn(
        when (section) {
            is TimelineSection.Day -> dayKey(section.from)
            is TimelineSection.Size -> sizes.bucketOf(section.low)
        },
    )

    private suspend fun current(): GridIndex = shown.filterNotNull().first().index

    private fun groupOf(value: Long, sort: SourceSort): Pair<Long, TimelineSection> =
        if (sort.byDate) dayGroup(value) else sizes.bucketOf(value).let { it to sizes.sectionOf(it) }
}
