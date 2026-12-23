package com.xjw.qalbum.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.xjw.qalbum.data.db.entity.OriginalBackupEntity
import kotlinx.coroutines.flow.Flow

/** 原图压缩记录与原图备份（见 [OriginalBackupEntity]） */
@Dao
interface OriginalBackupDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(item: OriginalBackupEntity): Long

    @Query("SELECT * FROM original_backups WHERE image_id = :imageId")
    suspend fun getByImageId(imageId: Long): OriginalBackupEntity?

    /** 详情里的压缩记录 */
    @Query("SELECT * FROM original_backups WHERE image_id = :imageId AND state = 'ready'")
    fun observeByImageId(imageId: Long): Flow<OriginalBackupEntity?>

    @Query("UPDATE original_backups SET state = 'ready' WHERE id = :id")
    suspend fun markReady(id: Long)

    @Query("UPDATE original_backups SET state = 'restoring' WHERE id = :id AND state = 'ready'")
    suspend fun markRestoring(id: Long): Int

    @Query("UPDATE original_backups SET state = 'ready' WHERE id = :id AND state = 'restoring'")
    suspend fun rollbackRestoring(id: Long): Int

    @Query("DELETE FROM original_backups WHERE id = :id")
    suspend fun delete(id: Long)

    /** 删掉备份后保留压缩记录，省下的空间从 [freedAt] 起计入「已清理」 */
    @Query("UPDATE original_backups SET backup_path = NULL, freed_at = :freedAt WHERE id IN (:ids)")
    suspend fun clearBackupPaths(ids: List<Long>, freedAt: Long)

    /** 未完成的替换与还原，启动时对账用 */
    @Query("SELECT * FROM original_backups WHERE state <> 'ready' AND id > :afterId ORDER BY id LIMIT :limit")
    suspend fun listUnfinished(afterId: Long, limit: Int): List<OriginalBackupEntity>

    /** 删除全部原图时只删到这一条，之后压缩的不算 */
    @Query("SELECT COALESCE(MAX(id), 0) FROM original_backups")
    suspend fun lastId(): Long

    @Query("SELECT * FROM original_backups WHERE state = 'ready' AND backup_path IS NOT NULL AND id > :afterId AND id <= :upTo ORDER BY id LIMIT :limit")
    suspend fun listReady(afterId: Long, limit: Int, upTo: Long = Long.MAX_VALUE): List<OriginalBackupEntity>

    @Query("""SELECT * FROM original_backups WHERE state = 'ready' AND backup_path IS NOT NULL
        AND expires_at <= :now AND id > :afterId ORDER BY id LIMIT :limit""")
    suspend fun listExpired(now: Long, afterId: Long, limit: Int): List<OriginalBackupEntity>

    @Query("""SELECT COUNT(*) AS count, COALESCE(SUM(original_size), 0) AS bytes FROM original_backups
        WHERE state = 'ready' AND backup_path IS NOT NULL""")
    fun observeStats(): Flow<CleanupDao.QuarantineStatsRow>

    /** 压缩省下的空间，只算原图已不在的记录 */
    @Query("""SELECT COUNT(*) AS count, COALESCE(SUM(MAX(original_size - compressed_size, 0)), 0) AS bytes
        FROM original_backups WHERE state = 'ready' AND backup_path IS NULL""")
    fun observeFreedStats(): Flow<ImageDao.CleanedStatsRow>

    /** 同上，[since] 之后的 */
    @Query("""SELECT COUNT(*) AS count, COALESCE(SUM(MAX(original_size - compressed_size, 0)), 0) AS bytes
        FROM original_backups WHERE state = 'ready' AND backup_path IS NULL AND freed_at >= :since""")
    fun observeFreedStatsSince(since: Long): Flow<ImageDao.CleanedStatsRow>
}
