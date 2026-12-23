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

/**
 * 条件复杂的网格（清理规则、聊天来源、回收站、归档、视频）共用的数据流：每次刷新查一遍有序清单（见 [GridIndex]），
 * 翻页、分组标题上的张数、快速滚动条、全选都用它。图库本身不走这里：它的查询只读索引，见 ImageRepository.timelinePager。
 */
internal class IndexedGrid(
    private val db: RoomDatabase,
    private val gate: RefreshGate,
    private val sizes: SizeBucketing = ImageSizeBuckets,
) {
    private class Shown(val index: GridIndex, val sort: SourceSort)

    /** 网格现在用的清单；换了条件、还没查出来时为 null */
    private val shown = MutableStateFlow<Shown?>(null)

    /** 分组标题上的张数 */
    val counts: Flow<Map<Long, Int>?> = shown.map { it?.index?.counts }

    /** 快速滚动条的目录 */
    val directory: Flow<ScrollDirectory?> = shown.map { grid ->
        grid?.run {
            if (sort.byDate) dateDirectory(index.counts, ascending = !sort.descending)
            else sizeDirectory(index.counts, ascending = !sort.descending, buckets = sizes)
        }
    }

    /** 按 [query]（见 gridQuery）分页，[tables] 有变化时重查；[rows] 按 id 取一页的整行 */
    fun <T : Any> pages(
        query: SupportSQLiteQuery, sort: SourceSort, vararg tables: String, rows: suspend (List<Long>) -> Map<Long, T>,
    ): Flow<PagingData<T>> {
        shown.value = null
        return Pager(
            // 占位：快速滚动条可直接拖到任意位置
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

    /** 全选：网格里的全部 */
    suspend fun allIds(): Set<Long> = current().ids.toHashSet()

    /** 点分组标题全选：这一天 / 这个大小区间的全部 */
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
