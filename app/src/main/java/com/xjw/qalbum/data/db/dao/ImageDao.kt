package com.xjw.qalbum.data.db.dao

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.xjw.qalbum.data.db.entity.ImageEntity
import kotlinx.coroutines.flow.Flow

/** 图片表的读写：扫描、时间线、家族、归档与统计 */
@Dao
interface ImageDao {

    @Query("SELECT * FROM images WHERE id IN (:ids)")
    suspend fun getAnyByIds(ids: List<Long>): List<ImageEntity>

    @Query("SELECT * FROM images WHERE path IN (:paths)")
    suspend fun getAnyByPaths(paths: List<String>): List<ImageEntity>

    /** 库里有没有图，决定是否显示首次引导 */
    @Query("SELECT EXISTS(SELECT 1 FROM images)")
    suspend fun hasAny(): Boolean

    /** 这些家族里还在原位置的文件；回收站里的与已删除的路径是内部地址 */
    @Query("SELECT * FROM images WHERE variant_group IN (:groups) AND path NOT LIKE 'qalbum-internal:%'")
    suspend fun getByFamilies(groups: List<Long>): List<ImageEntity>

    /** [archived] 为真时归档的图也可删除 */
    @Query("""SELECT * FROM images WHERE id IN (:ids)
        AND (status IN ('active','thumbnail_trash') OR (:archived AND status='archived'))
        AND (is_protected=0 OR :archived)""")
    suspend fun getLinkedCleanupEligible(ids: List<Long>, archived: Boolean = false): List<ImageEntity>

    @Query("""UPDATE images SET status='quarantine_pending' WHERE id IN (:ids)
        AND (status IN ('active','thumbnail_trash') OR (:archived AND status='archived'))
        AND (is_protected=0 OR :archived)""")
    suspend fun markLinkedQuarantinePending(ids: List<Long>, archived: Boolean = false): Int

    // ---- 写入 ----

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(image: ImageEntity): Long

    /** 只标记仍处于 [fromStatus] 的行：清空回收站途中被恢复的图不能再标成已删除。返回生效的行数 */
    @Query("""
        UPDATE images
        SET status = 'deleted', deleted_at = :deletedAt,
            path = 'qalbum-internal://deleted/' || id
        WHERE id IN (:ids) AND status = :fromStatus
    """)
    suspend fun markDeletedFromStatus(ids: List<Long>, deletedAt: Long, fromStatus: String): Int

    /** 文件移走后让出原路径，QQ 重新下载的同名文件才能入库 */
    @Query("""
        UPDATE images
        SET status = 'quarantined', path = 'qalbum-internal://quarantine/' || id
        WHERE id IN (:ids) AND status = 'quarantine_pending'
    """)
    suspend fun finalizeQuarantine(ids: List<Long>): Int

    @Query("UPDATE images SET status = CASE WHEN source_type='chatthumb' THEN 'thumbnail_trash' ELSE 'active' END WHERE id IN (:ids) AND status = 'quarantine_pending'")
    suspend fun rollbackQuarantinePending(ids: List<Long>): Int

    /** 原位置已没有文件、只剩一行索引时，让出路径 */
    @Query("""
        UPDATE images
        SET status = CASE WHEN status IN ('deleted', 'quarantined') THEN status ELSE 'missing' END,
            path = 'qalbum-internal://replaced/' || id
        WHERE path IN (:paths) AND status NOT IN ('quarantine_pending', 'restore_pending')
    """)
    suspend fun releaseStalePaths(paths: List<String>): Int

    /** 恢复前先占住目标路径；中断后由启动对账回滚或完成 */
    @Query("""
        UPDATE images SET status = 'restore_pending', path = :targetPath
        WHERE id = :id AND status = 'quarantined'
    """)
    suspend fun markRestorePending(id: Long, targetPath: String): Int

    @Query("""
        UPDATE images SET status = CASE WHEN source_type='chatthumb' THEN 'thumbnail_trash' ELSE 'active' END, last_seen = :lastSeen
        WHERE id = :id AND status = 'restore_pending'
    """)
    suspend fun finalizeRestore(id: Long, lastSeen: Long): Int

    /** [finalizeRestore] 的整批版本 */
    @Query("""
        UPDATE images SET status = CASE WHEN source_type='chatthumb' THEN 'thumbnail_trash' ELSE 'active' END, last_seen = :lastSeen
        WHERE id IN (:ids) AND status = 'restore_pending'
    """)
    suspend fun finalizeRestoreBatch(ids: List<Long>, lastSeen: Long): Int

    @Query("""
        UPDATE images
        SET status = 'quarantined', path = 'qalbum-internal://quarantine/' || id
        WHERE id = :id AND status = 'restore_pending'
    """)
    suspend fun rollbackRestorePending(id: Long): Int

    // ---- 扫描 ----

    /** 一个目录下各行的比对字段。[low] = "dir/"、[high] = "dir0"，正好覆盖以 "dir/" 开头的路径，走路径索引 */
    @Query("""
        SELECT id, path, size, mtime, status, mime, is_animated AS isAnimated
        FROM images
        WHERE path >= :low AND path < :high
    """)
    fun listScanRowsInPathRange(low: String, high: String): List<ScanRow>

    data class ScanRow(
        val id: Long,
        val path: String,
        val size: Long,
        val mtime: Long,
        val status: String,
        val mime: String,
        val isAnimated: Boolean,
    )

    /** 磁盘上已消失的图标为 missing，归档标记保留。`last_seen < :scanStart`：扫描途中刚恢复的图不能标成已消失 */
    @Query("UPDATE images SET status = 'missing' WHERE id IN (:ids) AND status IN ('active', 'thumbnail_trash', 'archived') AND last_seen < :scanStart")
    suspend fun markMissingByIds(ids: List<Long>, scanStart: Long)

    /** 整个目录消失时按路径范围标记，条件同 [markMissingByIds]；`+status` 让它走路径索引 */
    @Query("UPDATE images SET status = 'missing' WHERE path >= :low AND path < :high AND +status IN ('active', 'thumbnail_trash', 'archived') AND last_seen < :scanStart")
    suspend fun markMissingInPathRange(low: String, high: String, scanStart: Long)

    /** 文件以相同的大小与时间重新出现：恢复 missing 的行 */
    @Query("UPDATE images SET status = CASE WHEN source_type = 'chatthumb' THEN 'thumbnail_trash' ELSE 'active' END WHERE id IN (:ids) AND status = 'missing'")
    suspend fun reviveByIds(ids: List<Long>)

    /** 深度校验：只改格式与动图标记 */
    @Query("UPDATE images SET mime = :mime, is_animated = :isAnimated WHERE id = :id")
    suspend fun fixMimeType(id: Long, mime: String, isAnimated: Boolean)

    /**
     * 按扫描结果更新。读不到宽高（0）且内容没变时保留原值，内容变了就清掉压缩状态。
     * 已删除与回收站里的行不能改：前者的大小计入「已清理」，后者的路径由回收站管理
     */
    @Query("""
        UPDATE images
        SET source_type = :sourceType,
            size = :size,
            mtime = :mtime,
            date_bucket = CAST(strftime('%Y', :mtime / 1000, 'unixepoch', 'localtime') AS INTEGER) * 1000
                + CAST(strftime('%j', :mtime / 1000, 'unixepoch', 'localtime') AS INTEGER),
            last_seen = :lastSeen,
            mime = :mime,
            is_animated = :isAnimated,
            status = CASE
                WHEN status = 'archived' THEN 'archived'
                WHEN :sourceType = 'chatthumb' THEN 'thumbnail_trash'
                WHEN status = 'missing' THEN 'active'
                ELSE status
            END,
            width = CASE WHEN :width > 0 OR size != :size OR mtime != :mtime THEN :width ELSE width END,
            height = CASE WHEN :width > 0 OR size != :size OR mtime != :mtime THEN :height ELSE height END,
            optimized = CASE WHEN size != :size OR mtime != :mtime THEN 0 ELSE optimized END
        WHERE path = :path AND status IN ('active', 'missing', 'thumbnail_trash', 'archived')
    """)
    suspend fun updateFromScanByPath(
        path: String,
        sourceType: String,
        size: Long,
        mtime: Long,
        lastSeen: Long,
        mime: String,
        isAnimated: Boolean,
        width: Int,
        height: Int,
    )

    /** 批量插入新图，路径已存在的跳过 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(images: List<ImageEntity>)

    @Transaction
    suspend fun updateBatchFromScan(images: List<ImageEntity>) {
        images.forEach { image ->
            updateFromScanByPath(
                path = image.path,
                sourceType = image.sourceType,
                size = image.size,
                mtime = image.mtime,
                lastSeen = image.lastSeen,
                mime = image.mime,
                isAnimated = image.isAnimated,
                width = image.width,
                height = image.height,
            )
        }
    }

    // ---- 宽高补读与原图压缩 ----

    /** 还没读到宽高的行；补读失败的记 -1，不再重试 */
    @Query("""
        SELECT id, path FROM images
        WHERE width = 0 AND status IN ('active', 'thumbnail_trash', 'archived') AND id > :afterId
        ORDER BY id LIMIT :limit
    """)
    suspend fun rowsMissingSize(afterId: Long, limit: Int): List<PathRow>

    @Query("SELECT COUNT(*) FROM images WHERE width = 0 AND status IN ('active', 'thumbnail_trash', 'archived')")
    suspend fun countMissingSize(): Int

    @Query("UPDATE images SET width = :width, height = :height WHERE id = :id AND width = 0")
    suspend fun saveSize(id: Long, width: Int, height: Int)

    @Transaction
    suspend fun saveSizes(rows: List<SizeWrite>) {
        rows.forEach { saveSize(it.id, it.width, it.height) }
    }

    data class PathRow(val id: Long, val path: String)

    data class SizeWrite(val id: Long, val width: Int, val height: Int)

    /** 压缩或还原后写回大小、宽高与格式；文件在此期间变过时不匹配，返回 0 */
    @Query("""
        UPDATE images SET size = :size, width = :width, height = :height, optimized = :optimized, mime = :mime
        WHERE id = :id AND size = :expectedSize AND mtime = :expectedMtime
    """)
    suspend fun applyOptimization(
        id: Long, size: Long, width: Int, height: Int, optimized: Int, mime: String, expectedSize: Long, expectedMtime: Long,
    ): Int

    /** 压缩不划算或无法处理的记下，规则不再列出 */
    @Query("UPDATE images SET optimized = :state WHERE id = :id AND optimized = 0")
    suspend fun markOptimized(id: Long, state: Int)

    // ---- 单条 / 路径查询 ----

    @Query("SELECT * FROM images WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): ImageEntity?

    @Query("""
        SELECT COUNT(*) AS count, IFNULL(SUM(size), 0) AS bytes
        FROM images
        WHERE source_type = 'chatthumb' AND status = 'thumbnail_trash'
    """)
    fun observeThumbnailTrashSummary(): Flow<ThumbnailTrashSummary>

    /** 同上，一次性查询 */
    @Query("""
        SELECT COUNT(*) AS count, IFNULL(SUM(size), 0) AS bytes
        FROM images
        WHERE source_type = 'chatthumb' AND status = 'thumbnail_trash'
    """)
    suspend fun thumbnailTrashSummary(): ThumbnailTrashSummary

    data class ThumbnailTrashSummary(
        val count: Int,
        val bytes: Long,
    )

    // ---- 时间线分页 ----
    // 只取 id，整行由 IdPagingSource 按页再读。Stacked 为合并显示，只看 variant_hidden 与 status，翻页只读索引

    @Query("SELECT id FROM images WHERE variant_hidden = 0 AND status = 'active' ORDER BY mtime DESC, id DESC")
    fun pagingStackedTimeline(): PagingSource<Int, IdRow>

    @Query("SELECT id FROM images WHERE variant_hidden = 0 AND status = 'active' ORDER BY mtime, id")
    fun pagingStackedTimelineByDateAsc(): PagingSource<Int, IdRow>

    @Query("SELECT id FROM images WHERE variant_hidden = 0 AND status = 'active' ORDER BY variant_bytes DESC, id DESC")
    fun pagingStackedTimelineBySize(): PagingSource<Int, IdRow>

    @Query("SELECT id FROM images WHERE status = 'active' AND source_type <> 'chatthumb' ORDER BY mtime DESC, id DESC")
    fun pagingActiveTimeline(): PagingSource<Int, IdRow>

    @Query("SELECT id FROM images WHERE status = 'active' AND source_type <> 'chatthumb' ORDER BY mtime, id")
    fun pagingActiveTimelineByDateAsc(): PagingSource<Int, IdRow>

    @Query("SELECT id FROM images WHERE status = 'active' AND source_type <> 'chatthumb' ORDER BY size DESC, id DESC")
    fun pagingActiveTimelineBySize(): PagingSource<Int, IdRow>

    /** Room 的分页源不能直接返回 Long */
    data class IdRow(val id: Long)

    /** 各日期的张数；bucketKey = 年 × 1000 + 当年第几天 */
    @Query("""
        SELECT date_bucket AS bucketKey, COUNT(*) AS count
        FROM images
        WHERE status = 'active' AND source_type <> 'chatthumb' AND (:stacked = 0 OR variant_hidden = 0)
        GROUP BY date_bucket
    """)
    fun observeTimelineDateBucketCounts(stacked: Boolean): Flow<List<BucketCountRow>>

    @Query("""
        SELECT
            CASE
                WHEN size >= 10485760 THEN 100000
                WHEN size >= 1048576 THEN 10000 + (size / 1048576)
                WHEN size >= 102400 THEN 1000 + (size / 102400)
                WHEN size >= 10240 THEN 100 + (size / 10240)
                ELSE 0
            END AS bucketKey,
            COUNT(*) AS count
        FROM images
        WHERE status = 'active' AND source_type <> 'chatthumb'
        GROUP BY bucketKey
    """)
    fun observeTimelineSizeBucketCounts(): Flow<List<BucketCountRow>>

    /** 合并显示的大小分组，按整组合计 */
    @Query("""
        SELECT
            CASE
                WHEN variant_bytes >= 10485760 THEN 100000
                WHEN variant_bytes >= 1048576 THEN 10000 + (variant_bytes / 1048576)
                WHEN variant_bytes >= 102400 THEN 1000 + (variant_bytes / 102400)
                WHEN variant_bytes >= 10240 THEN 100 + (variant_bytes / 10240)
                ELSE 0
            END AS bucketKey,
            COUNT(*) AS count
        FROM images
        WHERE variant_hidden = 0 AND status = 'active'
        GROUP BY bucketKey
    """)
    fun observeStackedSizeBucketCounts(): Flow<List<BucketCountRow>>

    data class BucketCountRow(
        val bucketKey: Long,
        val count: Int,
    )

    // ---- 看图定位 ----
    // 先取当前图的序号，再按排序键向两侧各取一段 id。旧到新没有单独的方法，方向反过来用新到旧的

    @Query("SELECT COUNT(*) FROM images WHERE status = 'active' AND source_type <> 'chatthumb' AND (:stacked = 0 OR variant_hidden = 0)")
    suspend fun countActiveTimeline(stacked: Boolean): Int

    /** 新到旧排在它前面的张数 */
    @Query("""
        SELECT COUNT(*) FROM images
        WHERE status = 'active' AND source_type <> 'chatthumb' AND (:stacked = 0 OR variant_hidden = 0)
          AND (mtime > :mtime OR (mtime = :mtime AND id > :id))
    """)
    suspend fun timelineRankDateDesc(mtime: Long, id: Long, stacked: Boolean): Int

    /** 旧到新排在它前面的张数 */
    @Query("""
        SELECT COUNT(*) FROM images
        WHERE status = 'active' AND source_type <> 'chatthumb' AND (:stacked = 0 OR variant_hidden = 0)
          AND (mtime < :mtime OR (mtime = :mtime AND id < :id))
    """)
    suspend fun timelineRankDateAsc(mtime: Long, id: Long, stacked: Boolean): Int

    /** 大到小排在它前面的张数 */
    @Query("""
        SELECT COUNT(*) FROM images
        WHERE status = 'active' AND source_type <> 'chatthumb'
          AND (size > :size OR (size = :size AND id > :id))
    """)
    suspend fun timelineRankSizeDesc(size: Long, id: Long): Int

    /** 大到小、合并显示排在它前面的张数 */
    @Query("""
        SELECT COUNT(*) FROM images
        WHERE variant_hidden = 0 AND status = 'active'
          AND (variant_bytes > :bytes OR (variant_bytes = :bytes AND id > :id))
    """)
    suspend fun stackedRankSizeDesc(bytes: Long, id: Long): Int

    /** 新到旧排在后面（更旧）的一页 */
    @Query("""
        SELECT id FROM images
        WHERE status = 'active' AND source_type <> 'chatthumb' AND (:stacked = 0 OR variant_hidden = 0)
          AND (mtime < :mtime OR (mtime = :mtime AND id < :id))
        ORDER BY mtime DESC, id DESC
        LIMIT :limit
    """)
    suspend fun timelineIdsAfterDateDesc(mtime: Long, id: Long, limit: Int, stacked: Boolean): List<Long>

    /** 新到旧排在前面（更新）的一页，由近到远 */
    @Query("""
        SELECT id FROM images
        WHERE status = 'active' AND source_type <> 'chatthumb' AND (:stacked = 0 OR variant_hidden = 0)
          AND (mtime > :mtime OR (mtime = :mtime AND id > :id))
        ORDER BY mtime ASC, id ASC
        LIMIT :limit
    """)
    suspend fun timelineIdsBeforeDateDesc(mtime: Long, id: Long, limit: Int, stacked: Boolean): List<Long>

    /** 大到小排在后面（更小）的一页 */
    @Query("""
        SELECT id FROM images
        WHERE status = 'active' AND source_type <> 'chatthumb'
          AND (size < :size OR (size = :size AND id < :id))
        ORDER BY size DESC, id DESC
        LIMIT :limit
    """)
    suspend fun timelineIdsAfterSizeDesc(size: Long, id: Long, limit: Int): List<Long>

    /** 大到小排在前面（更大）的一页，由近到远 */
    @Query("""
        SELECT id FROM images
        WHERE status = 'active' AND source_type <> 'chatthumb'
          AND (size > :size OR (size = :size AND id > :id))
        ORDER BY size ASC, id ASC
        LIMIT :limit
    """)
    suspend fun timelineIdsBeforeSizeDesc(size: Long, id: Long, limit: Int): List<Long>

    /** 大到小、合并显示排在后面的一页 */
    @Query("""
        SELECT id FROM images
        WHERE variant_hidden = 0 AND status = 'active'
          AND (variant_bytes < :bytes OR (variant_bytes = :bytes AND id < :id))
        ORDER BY variant_bytes DESC, id DESC
        LIMIT :limit
    """)
    suspend fun stackedIdsAfterSizeDesc(bytes: Long, id: Long, limit: Int): List<Long>

    /** 大到小、合并显示排在前面的一页，由近到远 */
    @Query("""
        SELECT id FROM images
        WHERE variant_hidden = 0 AND status = 'active'
          AND (variant_bytes > :bytes OR (variant_bytes = :bytes AND id > :id))
        ORDER BY variant_bytes ASC, id ASC
        LIMIT :limit
    """)
    suspend fun stackedIdsBeforeSizeDesc(bytes: Long, id: Long, limit: Int): List<Long>

    // ---- 点分组标题全选 ----

    @Query("""
        SELECT id FROM images
        WHERE status = 'active' AND source_type <> 'chatthumb' AND (:stacked = 0 OR variant_hidden = 0)
          AND mtime >= :from AND mtime < :until
    """)
    suspend fun timelineIdsBetween(from: Long, until: Long, stacked: Boolean): List<Long>

    @Query("SELECT id FROM images WHERE status = 'active' AND source_type <> 'chatthumb' AND size >= :low AND size < :high")
    suspend fun timelineIdsBySize(low: Long, high: Long): List<Long>

    @Query("""
        SELECT id FROM images
        WHERE variant_hidden = 0 AND status = 'active'
          AND variant_bytes >= :low AND variant_bytes < :high
    """)
    suspend fun stackedIdsBySize(low: Long, high: Long): List<Long>

    // ---- 首页统计 ----

    /** 「已清理」累计：由本应用永久删除的张数与大小；磁盘上自行消失的是 missing，不算在内 */
    @Query("SELECT COUNT(*) AS count, IFNULL(SUM(size), 0) AS bytes FROM images WHERE status = 'deleted'")
    fun observeCleanedStats(): Flow<CleanedStatsRow>

    /** 同上，[since] 之后删除的 */
    @Query("SELECT COUNT(*) AS count, IFNULL(SUM(size), 0) AS bytes FROM images WHERE status = 'deleted' AND deleted_at >= :since")
    fun observeCleanedStatsSince(since: Long): Flow<CleanedStatsRow>

    data class CleanedStatsRow(val count: Int, val bytes: Long)

    @Query("""
        SELECT source_type AS source, COUNT(*) AS count, IFNULL(SUM(size), 0) AS bytes
        FROM images
        WHERE status = 'active' AND source_type <> 'chatthumb'
        GROUP BY source_type
    """)
    fun observeSourceBreakdown(): Flow<List<SourceBreakdownRow>>

    /** 同上，一次性查询 */
    @Query("""
        SELECT source_type AS source, COUNT(*) AS count, IFNULL(SUM(size), 0) AS bytes
        FROM images
        WHERE status = 'active' AND source_type <> 'chatthumb'
        GROUP BY source_type
    """)
    suspend fun sourceBreakdown(): List<SourceBreakdownRow>

    data class SourceBreakdownRow(
        val source: String,
        val count: Int,
        val bytes: Long,
    )

    // ---- 图片家族（见 QqCachePaths.familyKey） ----

    /** 家族的现存版本，依次为原图、预览图、其他、缩略图 */
    @Query("""
        SELECT * FROM images
        WHERE variant_group = :group AND status IN ('active', 'thumbnail_trash')
        ORDER BY CASE source_type WHEN 'chatraw' THEN 0 WHEN 'chatimg' THEN 1 WHEN 'chatthumb' THEN 3 ELSE 2 END, size DESC, id
    """)
    suspend fun familyMembers(group: Long): List<ImageEntity>

    /** 删除确认用：所选图片的大小、家族与归档标记 */
    @Query("""
        SELECT id, size, variant_group AS variantGroup, is_protected AS isArchived
        FROM images WHERE id IN (:ids)
    """)
    suspend fun deleteFactRows(ids: List<Long>): List<DeleteFactRow>

    data class DeleteFactRow(val id: Long, val size: Long, val variantGroup: Long?, val isArchived: Boolean)

    /** 这些家族的现存版本；[archived] 为真时也算归档隐藏的 */
    @Query("""SELECT id, variant_group AS variantGroup, size FROM images WHERE variant_group IN (:groups)
        AND (status IN ('active', 'thumbnail_trash') OR (:archived AND status = 'archived'))""")
    suspend fun familyMemberSizes(groups: List<Long>, archived: Boolean = false): List<FamilyMemberSize>

    data class FamilyMemberSize(val id: Long, val variantGroup: Long, val size: Long)

    // ---- 归档（见 ArchiveManager） ----
    // 按整个家族设置，回收站里的不动；`+status` 让它按家族查找，不走状态索引

    /** 连同其他版本标为归档 */
    @Query("""
        UPDATE images SET is_protected = 1
        WHERE is_protected = 0 AND +status IN ('active', 'thumbnail_trash', 'missing', 'archived')
          AND (id IN (:ids) OR variant_group IN (SELECT variant_group FROM images WHERE id IN (:ids) AND variant_group IS NOT NULL))
    """)
    suspend fun protectFamilies(ids: List<Long>): Int

    /** 不显示归档时，把归档的图移出图库 */
    @Query("""
        UPDATE images SET status = 'archived'
        WHERE is_protected = 1 AND +status IN ('active', 'thumbnail_trash')
          AND (id IN (:ids) OR variant_group IN (SELECT variant_group FROM images WHERE id IN (:ids) AND variant_group IS NOT NULL))
    """)
    suspend fun hideFamilies(ids: List<Long>): Int

    /** 取消归档，恢复原来的状态 */
    @Query("""
        UPDATE images SET is_protected = 0,
            status = CASE WHEN status <> 'archived' THEN status WHEN source_type = 'chatthumb' THEN 'thumbnail_trash' ELSE 'active' END
        WHERE is_protected = 1
          AND (id IN (:ids) OR variant_group IN (SELECT variant_group FROM images WHERE id IN (:ids) AND variant_group IS NOT NULL))
    """)
    suspend fun unprotectFamilies(ids: List<Long>): Int

    /** 归档；[hidden] 为真时不在图库显示 */
    @Transaction
    suspend fun archive(ids: List<Long>, hidden: Boolean) {
        ids.chunked(ARCHIVE_CHUNK).forEach { page ->
            protectFamilies(page)
            if (hidden) hideFamilies(page)
        }
    }

    @Transaction
    suspend fun unarchive(ids: List<Long>) {
        ids.chunked(ARCHIVE_CHUNK).forEach { unprotectFamilies(it) }
    }

    /** 后来入库的版本跟随已归档的家族一起归档 */
    @Query("""
        UPDATE images SET is_protected = 1
        WHERE is_protected = 0 AND +status IN ('active', 'thumbnail_trash', 'missing', 'archived')
          AND variant_group IN (SELECT variant_group FROM images INDEXED BY index_images_stats
              WHERE is_protected = 1 AND variant_group IS NOT NULL
                AND status IN ('active', 'thumbnail_trash', 'missing', 'archived'))
    """)
    suspend fun protectArchivedFamilies(): Int

    @Query("UPDATE images SET status = 'archived' WHERE is_protected = 1 AND status IN ('active', 'thumbnail_trash')")
    suspend fun hideArchived(): Int

    @Query("UPDATE images SET status = CASE WHEN source_type = 'chatthumb' THEN 'thumbnail_trash' ELSE 'active' END WHERE status = 'archived'")
    suspend fun showArchived(): Int

    /** 按「是否在图库显示」的设置统一归档图的状态 */
    @Transaction
    suspend fun syncArchive(hidden: Boolean): Int = protectArchivedFamilies() + if (hidden) hideArchived() else showArchived()

    /** 归档的张数，同一张图的各版本算一张 */
    @Query("SELECT COUNT(DISTINCT COALESCE(variant_group, -id)) FROM images WHERE is_protected = 1 AND status IN (:statuses)")
    suspend fun archiveCount(statuses: List<String>): Int
}

/** id 在语句里出现两次，每块不超过 SQLite 变量上限的一半 */
private const val ARCHIVE_CHUNK = 400
