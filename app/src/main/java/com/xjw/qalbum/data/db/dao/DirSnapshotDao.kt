package com.xjw.qalbum.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.xjw.qalbum.data.db.entity.DirSnapshotEntity

/** 目录快照，增量扫描据此跳过没有变化的目录 */
@Dao
interface DirSnapshotDao {

    @Query("SELECT * FROM dir_snapshots")
    suspend fun listAll(): List<DirSnapshotEntity>

    /** 上次扫描的是不是 [low]–[high] 之外的目录 */
    @Query("SELECT EXISTS(SELECT 1 FROM dir_snapshots WHERE dir_path < :low OR dir_path >= :high)")
    suspend fun anyOutside(low: String, high: String): Boolean

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<DirSnapshotEntity>)

    @Query("DELETE FROM dir_snapshots WHERE dir_path IN (:paths)")
    suspend fun deleteByPaths(paths: List<String>)
}
