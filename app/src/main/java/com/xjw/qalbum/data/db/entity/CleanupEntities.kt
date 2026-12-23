package com.xjw.qalbum.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** 回收站记录：移入回收站的文件保存在应用目录，到期前可以恢复 */
@Entity(
    tableName = "quarantine",
    indices = [
        Index(value = ["image_id"], unique = true),
        Index("state"),
        Index("group_id"),
    ],
)
data class QuarantineEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "image_id") val imageId: Long,
    @ColumnInfo(name = "original_path") val originalPath: String,
    @ColumnInfo(name = "quarantine_path") val quarantinePath: String,
    @ColumnInfo(name = "thumbnail_path") val thumbnailPath: String? = null,
    @ColumnInfo(name = "reason") val reason: String,
    /** 已不用，下次改表时去掉 */
    @ColumnInfo(name = "ocr_summary") val ocrSummary: String? = null,
    @ColumnInfo(name = "size") val size: Long,
    @ColumnInfo(name = "quarantined_at") val quarantinedAt: Long,
    @ColumnInfo(name = "expires_at") val expiresAt: Long,
    /** pending 移入中，ready 可恢复，restoring 恢复中；中断后启动时对账 */
    @ColumnInfo(name = "state") val state: String = "ready",
    /** 一次删除的同一张图的各个版本共用一个组号 */
    @ColumnInfo(name = "group_id") val groupId: String? = null,
    @ColumnInfo(name = "file_count", defaultValue = "1") val fileCount: Int = 1,
    /** 移动前文件的大小、inode 与时间，中断后据此核对副本 */
    @ColumnInfo(name = "source_stamp") val sourceStamp: String? = null,
)
