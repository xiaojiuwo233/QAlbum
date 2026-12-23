package com.xjw.qalbum.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.sqlite.db.SupportSQLiteQuery
import com.xjw.qalbum.data.db.entity.QuarantineEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface CleanupDao {

    // ---- 回收站 ----

    /** 批量插入回收站记录（移入回收站时一批写入，避免逐条事务各自 fsync）。 */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertQuarantineAll(items: List<QuarantineEntity>): List<Long>

    @Query("SELECT COUNT(DISTINCT group_id) FROM quarantine WHERE state='ready'")
    suspend fun countQuarantine(): Int

    /** 最后一条回收站记录的 id：清空时只清到这里，之后才移入的不算 */
    @Query("SELECT COALESCE(MAX(id), 0) FROM quarantine")
    suspend fun lastQuarantineId(): Long

    /** keyset 分页遍历（一键清理逐页 purge，避免全量装载）；purge 删行后旧 id ≤ afterId 自然出后续页。 */
    @Query("""SELECT q.* FROM quarantine q WHERE q.state='ready' AND q.id>:afterId AND q.id<=:upTo
        AND q.id=(SELECT MIN(s.id) FROM quarantine s WHERE s.group_id=q.group_id AND s.state='ready')
        ORDER BY q.id LIMIT :limit""")
    suspend fun listQuarantinePaged(afterId: Long, limit: Int, upTo: Long = Long.MAX_VALUE): List<QuarantineEntity>

    /**
     * 已过期回收站记录（expires_at ≤ now），keyset 分页：过期自动清理逐页取出后走
     * purgeByRecords 批删（复用 IFileOps 批删范式），afterId 防止个别 purge 失败时原地打转。
     * quarantine 行数最多数万，expires_at 无索引的逐行过滤可接受，不为此加索引。
     */
    @Query("""SELECT q.* FROM quarantine q WHERE q.state='ready' AND q.expires_at<=:now AND q.id>:afterId
        AND q.id=(SELECT MIN(s.id) FROM quarantine s WHERE s.group_id=q.group_id AND s.state='ready')
        ORDER BY q.id LIMIT :limit""")
    suspend fun listExpiredQuarantinePaged(now: Long, afterId: Long, limit: Int): List<QuarantineEntity>

    /** 未完成文件操作的持久化日志；启动时按 id keyset 对账。 */
    @Query("SELECT * FROM quarantine WHERE state <> 'ready' AND id > :afterId ORDER BY id ASC LIMIT :limit")
    suspend fun listPendingQuarantinePaged(afterId: Long, limit: Int): List<QuarantineEntity>

    @Query("SELECT * FROM quarantine WHERE id = :id LIMIT 1")
    suspend fun getQuarantineById(id: Long): QuarantineEntity?

    @Query("SELECT * FROM quarantine WHERE group_id = :groupId ORDER BY id")
    suspend fun getQuarantineGroup(groupId: String): List<QuarantineEntity>

    /** 批量恢复用；调用方分块控制变量上限 */
    @Query("SELECT * FROM quarantine WHERE id IN (:ids)")
    suspend fun getQuarantineByIds(ids: List<Long>): List<QuarantineEntity>

    /** 多组的全部记录（批量清理用）；调用方分块控制变量上限 */
    @Query("SELECT * FROM quarantine WHERE group_id IN (:groupIds) ORDER BY id")
    suspend fun getQuarantineGroups(groupIds: List<String>): List<QuarantineEntity>

    @Query("UPDATE quarantine SET state = 'ready', thumbnail_path = :thumbnailPath WHERE id = :id")
    suspend fun markQuarantineReady(id: Long, thumbnailPath: String?)

    @Query("UPDATE quarantine SET state = 'restoring' WHERE id IN (:ids) AND state = 'ready'")
    suspend fun markQuarantineRestoringBatch(ids: List<Long>): Int

    @Query("UPDATE quarantine SET state = 'ready' WHERE id = :id AND state = 'restoring'")
    suspend fun rollbackQuarantineRestore(id: Long): Int

    @Query("DELETE FROM quarantine WHERE id = :id")
    suspend fun deleteQuarantine(id: Long)

    @Query("DELETE FROM quarantine WHERE id IN (:ids)")
    suspend fun deleteQuarantineBatch(ids: List<Long>): Int

    /** 批量删除回收站记录（一键清理逐页批删，避免逐条事务）；调用方分块控制在 SQLite 变量上限内。 */
    @Query("DELETE FROM quarantine WHERE id IN (:ids)")
    suspend fun deleteQuarantineByIds(ids: List<Long>)

    @Query("SELECT COUNT(DISTINCT group_id) AS count, IFNULL(SUM(size), 0) AS bytes FROM quarantine WHERE state='ready'")
    fun observeQuarantineStats(): Flow<QuarantineStatsRow>

    // ---- 回收站页（查询由 RecycleBinSql 拼出） ----

    @RawQuery
    suspend fun trashUnits(query: SupportSQLiteQuery): List<TrashUnit>

    @RawQuery
    suspend fun backupUnits(query: SupportSQLiteQuery): List<BackupUnit>

    /** 回收站里的删除原因与各自的张数 */
    @Query("SELECT reason, COUNT(DISTINCT group_id) AS count FROM quarantine WHERE state = 'ready' GROUP BY reason")
    fun observeTrashReasons(): Flow<List<TrashReasonRow>>

    /** 选中的图（每组的代表图）对应的回收站记录；`+state` 让它按图片 id 找，不然每批都把整个回收站翻一遍 */
    @Query("SELECT * FROM quarantine WHERE +state = 'ready' AND image_id IN (:imageIds)")
    suspend fun readyByImageIds(imageIds: List<Long>): List<QuarantineEntity>

    data class QuarantineStatsRow(val count: Int, val bytes: Long)
}
