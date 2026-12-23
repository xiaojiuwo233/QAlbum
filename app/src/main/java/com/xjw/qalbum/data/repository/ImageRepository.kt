package com.xjw.qalbum.data.repository

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import com.xjw.qalbum.data.db.dao.ImageDao
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.data.paging.RefreshGate
import com.xjw.qalbum.domain.model.GallerySort
import com.xjw.qalbum.domain.model.TimelineWindow
import com.xjw.qalbum.data.paging.BulkWrites
import com.xjw.qalbum.data.paging.IdPagingSource
import com.xjw.qalbum.data.paging.calmDuringBulkWrites
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transform

/** 图片查询，供界面使用 */
class ImageRepository(
    private val imageDao: ImageDao,
) {

    // ---- 时间线 ----

    /**
     * 时间线的分页流；[stacked] 为合并显示。开启占位，快速滚动可以拖到任意位置，跳得远时（[JUMP_THRESHOLD]）
     * 在目标位置重新加载
     */
    fun timelinePager(sort: GallerySort, stacked: Boolean, gate: RefreshGate): Flow<PagingData<ImageEntity>> {
        return Pager(
            config = PagingConfig(
                pageSize = 50,
                prefetchDistance = 200,
                // 跳到远处后一次铺满一两屏
                initialLoadSize = 150,
                enablePlaceholders = true,
                jumpThreshold = JUMP_THRESHOLD,
            ),
            pagingSourceFactory = gate.gated { timelineSource(sort, stacked) },
        ).flow
    }

    internal fun timelineSource(sort: GallerySort, stacked: Boolean): PagingSource<Int, ImageEntity> {
        val ids = when (sort) {
            GallerySort.DATE_DESC -> if (stacked) imageDao.pagingStackedTimeline() else imageDao.pagingActiveTimeline()
            GallerySort.DATE_ASC -> if (stacked) imageDao.pagingStackedTimelineByDateAsc() else imageDao.pagingActiveTimelineByDateAsc()
            GallerySort.SIZE_DESC -> if (stacked) imageDao.pagingStackedTimelineBySize() else imageDao.pagingActiveTimelineBySize()
        }
        return IdPagingSource(ids, ::byIds)
    }

    fun observeTimelineDateBucketCounts(stacked: Boolean): Flow<Map<Long, Int>> =
        imageDao.observeTimelineDateBucketCounts(stacked).map { rows -> rows.toBucketCountMap() }.throttleLatest()

    fun observeTimelineSizeBucketCounts(stacked: Boolean): Flow<Map<Long, Int>> =
        (if (stacked) imageDao.observeStackedSizeBucketCounts() else imageDao.observeTimelineSizeBucketCounts())
            .map { rows -> rows.toBucketCountMap() }.throttleLatest()

    // ---- 点分组标题全选 ----

    suspend fun timelineIdsBetween(from: Long, until: Long, stacked: Boolean): List<Long> =
        imageDao.timelineIdsBetween(from, until, stacked)

    /** 大小在 [low, high) 内的图，合并显示时按整组合计 */
    suspend fun timelineIdsBySize(low: Long, high: Long, stacked: Boolean): List<Long> =
        if (stacked) imageDao.stackedIdsBySize(low, high) else imageDao.timelineIdsBySize(low, high)

    // ---- 看图时间线 ----

    /**
     * 以 [anchor] 为中心取一段 id（前后各至多 [radius] 个），并给出序号与总数。
     * [anchor] 已不在时间线时仍按它的排序键定位，并保留在窗口里
     */
    suspend fun timelineWindowAround(
        anchor: ImageEntity,
        sort: GallerySort,
        stacked: Boolean,
        radius: Int = TIMELINE_WINDOW_RADIUS,
    ): TimelineWindow {
        val rank = when (sort) {
            GallerySort.DATE_DESC -> imageDao.timelineRankDateDesc(anchor.mtime, anchor.id, stacked)
            GallerySort.DATE_ASC -> imageDao.timelineRankDateAsc(anchor.mtime, anchor.id, stacked)
            GallerySort.SIZE_DESC -> if (stacked) imageDao.stackedRankSizeDesc(anchor.variantBytes, anchor.id)
                else imageDao.timelineRankSizeDesc(anchor.size, anchor.id)
        }
        val total = imageDao.countActiveTimeline(stacked)
        val before = timelineIdsBefore(anchor, sort, radius, stacked)
        val after = timelineIdsAfter(anchor, sort, radius, stacked)
        val ids = ArrayList<Long>(before.size + 1 + after.size).apply {
            addAll(before)
            add(anchor.id)
            addAll(after)
        }
        return TimelineWindow(total = total, rank = rank, ids = ids, anchorIndex = before.size)
    }

    /** [anchor] 之后的一页 id，按时间线顺序 */
    suspend fun timelineIdsAfter(anchor: ImageEntity, sort: GallerySort, limit: Int, stacked: Boolean): List<Long> = when (sort) {
        GallerySort.DATE_DESC -> imageDao.timelineIdsAfterDateDesc(anchor.mtime, anchor.id, limit, stacked)
        // 旧到新的后方就是新到旧的前方
        GallerySort.DATE_ASC -> imageDao.timelineIdsBeforeDateDesc(anchor.mtime, anchor.id, limit, stacked)
        GallerySort.SIZE_DESC -> if (stacked) imageDao.stackedIdsAfterSizeDesc(anchor.variantBytes, anchor.id, limit)
            else imageDao.timelineIdsAfterSizeDesc(anchor.size, anchor.id, limit)
    }

    /** [anchor] 之前的一页 id，按时间线顺序 */
    suspend fun timelineIdsBefore(anchor: ImageEntity, sort: GallerySort, limit: Int, stacked: Boolean): List<Long> = when (sort) {
        GallerySort.DATE_DESC -> imageDao.timelineIdsBeforeDateDesc(anchor.mtime, anchor.id, limit, stacked).reversed()
        GallerySort.DATE_ASC -> imageDao.timelineIdsAfterDateDesc(anchor.mtime, anchor.id, limit, stacked).reversed()
        GallerySort.SIZE_DESC -> (if (stacked) imageDao.stackedIdsBeforeSizeDesc(anchor.variantBytes, anchor.id, limit)
            else imageDao.timelineIdsBeforeSizeDesc(anchor.size, anchor.id, limit)).reversed()
    }

    // ---- 详情 ----

    suspend fun getById(id: Long): ImageEntity? = imageDao.getById(id)

    suspend fun byIds(ids: List<Long>): Map<Long, ImageEntity> = imageDao.getAnyByIds(ids).associateBy { it.id }

    suspend fun familyMembers(group: Long): List<ImageEntity> = imageDao.familyMembers(group)

    // ---- 首页统计 ----

    fun observeCleanedStats(): Flow<ImageDao.CleanedStatsRow> = imageDao.observeCleanedStats().calmDuringBulkWrites()
    fun observeCleanedStatsSince(since: Long): Flow<ImageDao.CleanedStatsRow> = imageDao.observeCleanedStatsSince(since).calmDuringBulkWrites()
    fun observeSourceBreakdown(): Flow<List<ImageDao.SourceBreakdownRow>> = imageDao.observeSourceBreakdown().throttleLatest()
    fun observeThumbnailTrashSummary(): Flow<ImageDao.ThumbnailTrashSummary> =
        imageDao.observeThumbnailTrashSummary().calmDuringBulkWrites()

    companion object {
        /** 看图时前后各取的 id 数，用完再续 */
        const val TIMELINE_WINDOW_RADIUS = 500

        /** 离已加载范围超过这么多项时直接在目标位置重新加载 */
        const val JUMP_THRESHOLD = 600
    }
}

private fun List<ImageDao.BucketCountRow>.toBucketCountMap(): Map<Long, Int> =
    associate { row -> row.bucketKey to row.count }

/** 首页统计的重查间隔，扫描期间每次提交都会让它失效 */
private const val AGGREGATE_THROTTLE_MS = 1_500L

/**
 * 发出一个结果后停 [periodMs] 再取，期间的多次失效合并为一次重查。不能用 sample 或 debounce：它们照样每次都重查，
 * 只是丢掉结果
 */
private fun <T> Flow<T>.throttleLatest(periodMs: Long = AGGREGATE_THROTTLE_MS): Flow<T> =
    transform { value ->
        emit(value)
        delay(periodMs)
        BulkWrites.awaitIdle(BulkWrites.REFRESH_MS - periodMs)
    }
