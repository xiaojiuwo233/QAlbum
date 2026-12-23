package com.xjw.qalbum.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/** 目录快照：增量扫描只看修改时间变了的目录。与该目录的图片在同一个事务里提交，扫描中断后没提交的目录下次重扫 */
@Entity(tableName = "dir_snapshots")
data class DirSnapshotEntity(
    /** 目录的绝对路径，如 …/chatpic/chatimg/abc */
    @PrimaryKey @ColumnInfo(name = "dir_path") val dirPath: String,

    /** 上次扫描时目录的修改时间（毫秒，精度到秒） */
    @ColumnInfo(name = "mtime") val mtime: Long,

    /** 上次扫描完成的时间，用来判断同一秒内又有变化的情况 */
    @ColumnInfo(name = "scanned_at") val scannedAt: Long,
)
