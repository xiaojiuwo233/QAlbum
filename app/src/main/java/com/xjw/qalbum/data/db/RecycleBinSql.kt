package com.xjw.qalbum.data.db

import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import com.xjw.qalbum.data.paging.gridQuery
import com.xjw.qalbum.domain.model.SourceSort

/**
 * 回收站页的查询。移入回收站的图按组（一次删除的同一张图的各版本）一格，由组里最大的文件代表；压缩前的原图每张一格。
 * 日期按移入回收站（压缩）的时间，大小按整组合计（原图备份的大小）。清单里的 id 都是图片 id。
 */
object RecycleBinSql {

    private const val COLUMNS = """i.*, q.original_path AS q_origin, q.group_id AS q_group, q.reason AS q_reason,
        q.quarantined_at AS q_at, q.expires_at AS q_expires, q.quarantine_path AS q_file, q.thumbnail_path AS q_thumb"""

    private fun query(sql: String, args: List<Any>): SupportSQLiteQuery = SimpleSQLiteQuery(sql, args.toTypedArray())

    // ---- 移入回收站的图 ----

    /** 有序清单；[reasons] 为 null 时不按删除原因筛选。只有一个 max() 聚合时，SQLite 的裸列取自最大的那一行 */
    fun trashIndex(sort: SourceSort, reasons: List<String>?): SupportSQLiteQuery = gridQuery(
        """(SELECT id, image_id, quarantined_at, SUM(size) AS bytes, MAX(size) FROM quarantine WHERE state = 'ready'""" +
            reasons?.let { " AND reason IN (${it.joinToString(",") { "?" }})" }.orEmpty() + " GROUP BY group_id)",
        reasons.orEmpty(), sort, id = "image_id", time = "quarantined_at", bytes = "bytes", tie = "id",
    )

    /** 一页的格子：[imageIds] 是各组的代表图 */
    fun trashUnits(imageIds: List<Long>): SupportSQLiteQuery = query(
        """SELECT $COLUMNS, u.files AS q_files, u.bytes AS q_bytes FROM quarantine q
            JOIN images i ON i.id = q.image_id
            JOIN (SELECT group_id, COUNT(*) AS files, SUM(size) AS bytes FROM quarantine WHERE state = 'ready' AND group_id IN
                (SELECT group_id FROM quarantine WHERE image_id IN (${imageIds.joinToString(",")})) GROUP BY group_id) u ON u.group_id = q.group_id
            WHERE q.image_id IN (${imageIds.joinToString(",")})""",
        emptyList(),
    )

    /** 一组里的各个版本（看图时切换），大的在前 */
    fun trashMembers(groupId: String): SupportSQLiteQuery = query(
        "SELECT $COLUMNS, 1 AS q_files, q.size AS q_bytes FROM quarantine q CROSS JOIN images i ON i.id = q.image_id " +
            "WHERE q.group_id = ? AND q.state = 'ready' ORDER BY q.size DESC, q.id",
        listOf(groupId),
    )

    // ---- 压缩前的原图 ----

    fun backupIndex(sort: SourceSort): SupportSQLiteQuery = gridQuery(
        "original_backups WHERE state = 'ready' AND backup_path IS NOT NULL",
        emptyList(), sort, id = "image_id", time = "created_at", bytes = "original_size", tie = "id",
    )

    fun backupUnits(imageIds: List<Long>): SupportSQLiteQuery = query(
        "SELECT i.*, b.created_at AS b_created, b.expires_at AS b_expires, b.original_size AS b_size " +
            "FROM original_backups b JOIN images i ON i.id = b.image_id WHERE b.image_id IN (${imageIds.joinToString(",")})",
        emptyList(),
    )
}
