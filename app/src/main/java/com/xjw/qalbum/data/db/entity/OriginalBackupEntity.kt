package com.xjw.qalbum.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 原图压缩记录：压缩前先写一条 pending，替换成功后转为 ready，之后作为这张图的压缩记录保留。
 *
 * - [path]：QQ 缓存里的位置，压缩后的文件仍在这里；
 * - [backupPath]：原图备份，为 null 表示没有保留或已删除；
 * - [freedAt]：空间真正腾出来的时间，即压缩时间或原图备份删掉的时间。
 */
@Entity(
    tableName = "original_backups",
    indices = [Index(value = ["image_id"], unique = true), Index("state")],
)
data class OriginalBackupEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "image_id") val imageId: Long,
    @ColumnInfo(name = "path") val path: String,
    @ColumnInfo(name = "backup_path") val backupPath: String?,
    @ColumnInfo(name = "original_size") val originalSize: Long,
    @ColumnInfo(name = "original_mtime") val originalMtime: Long,
    @ColumnInfo(name = "original_width") val originalWidth: Int,
    @ColumnInfo(name = "original_height") val originalHeight: Int,
    @ColumnInfo(name = "compressed_size") val compressedSize: Long,
    @ColumnInfo(name = "compressed_width") val compressedWidth: Int,
    @ColumnInfo(name = "compressed_height") val compressedHeight: Int,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "expires_at") val expiresAt: Long,
    /** pending 替换中，ready 已替换，restoring 还原中 */
    @ColumnInfo(name = "state") val state: String,
    @ColumnInfo(name = "quality", defaultValue = "0") val quality: Int = 0,
    /** 压缩前的格式；为 null 时是 JPEG */
    @ColumnInfo(name = "original_mime") val originalMime: String? = null,
    @ColumnInfo(name = "freed_at") val freedAt: Long? = null,
)
