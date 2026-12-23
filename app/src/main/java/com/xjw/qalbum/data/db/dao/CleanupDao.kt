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

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertQuarantineAll(items: List<QuarantineEntity>): List<Long>

    @Query("SELECT COUNT(DISTINCT group_id) FROM quarantine WHERE state='ready'")
    suspend fun countQuarantine(): Int

    /** 清空回收站时只清到这一条，之后移入的不算 */
    @Query("SELECT COALESCE(MAX(id), 0) FROM quarantine")
    suspend fun lastQuarantineId(): Long

    /** 按 id 分页遍历全部记录 */
    @Query("""SELECT q.* FROM quarantine q WHERE q.state='ready' AND q.id>:afterId AND q.id<=:upTo
        AND q.id=(SELECT MIN(s.id) FROM quarantine s WHERE s.group_id=q.group_id AND s.state='ready')
        ORDER BY q.id LIMIT :limit""")
    suspend fun listQuarantinePaged(afterId: Long, limit: Int, upTo: Long = Long.MAX_VALUE): List<QuarantineEntity>

    /** 按 id 分页取已到期的记录 */
    @Query("""SELECT q.* FROM quarantine q WHERE q.state='ready' AND q.expires_at<=:now AND q.id>:afterId
        AND q.id=(SELECT MIN(s.id) FROM quarantine s WHERE s.group_id=q.group_id AND s.state='ready')
        ORDER BY q.id LIMIT :limit""")
    suspend fun listExpiredQuarantinePaged(now: Long, afterId: Long, limit: Int): List<QuarantineEntity>

    /** 未完成的文件操作，启动时对账用 */
    @Query("SELECT * FROM quarantine WHERE state <> 'ready' AND id > :afterId ORDER BY id ASC LIMIT :limit")
    suspend fun listPendingQuarantinePaged(afterId: Long, limit: Int): List<QuarantineEntity>

    @Query("SELECT * FROM quarantine WHERE id = :id LIMIT 1")
    suspend fun getQuarantineById(id: Long): QuarantineEntity?

    @Query("SELECT * FROM quarantine WHERE group_id = :groupId ORDER BY id")
    suspend fun getQuarantineGroup(groupId: String): List<QuarantineEntity>

    /** 参数是列表的方法由调用方分块，不超过 SQLite 的变量上限 */
    @Query("SELECT * FROM quarantine WHERE id IN (:ids)")
    suspend fun getQuarantineByIds(ids: List<Long>): List<QuarantineEntity>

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

    @Query("DELETE FROM quarantine WHERE id IN (:ids)")
    suspend fun deleteQuarantineByIds(ids: List<Long>)

    @Query("SELECT COUNT(DISTINCT group_id) AS count, IFNULL(SUM(size), 0) AS bytes FROM quarantine WHERE state='ready'")
    fun observeQuarantineStats(): Flow<QuarantineStatsRow>

    // ---- 回收站页（查询见 RecycleBinSql） ----

    @RawQuery
    suspend fun trashUnits(query: SupportSQLiteQuery): List<TrashUnit>

    @RawQuery
    suspend fun backupUnits(query: SupportSQLiteQuery): List<BackupUnit>

    /** 回收站里的删除原因与各自的张数 */
    @Query("SELECT reason, COUNT(DISTINCT group_id) AS count FROM quarantine WHERE state = 'ready' GROUP BY reason")
    fun observeTrashReasons(): Flow<List<TrashReasonRow>>

    /** 选中的图（每组的代表图）对应的记录；`+state` 让它按图片 id 查找 */
    @Query("SELECT * FROM quarantine WHERE +state = 'ready' AND image_id IN (:imageIds)")
    suspend fun readyByImageIds(imageIds: List<Long>): List<QuarantineEntity>

    data class QuarantineStatsRow(val count: Int, val bytes: Long)
}
