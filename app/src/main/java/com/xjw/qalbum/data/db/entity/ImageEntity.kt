package com.xjw.qalbum.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.xjw.qalbum.domain.model.dayKey
import com.xjw.qalbum.domain.model.isSameFile

/**
 * 图片表，只记录扫描能直接得到的文件信息。
 *
 * - `variant_group`：家族键，同一张 QQ 图片的原图、预览图、缩略图相同（见 QqCachePaths.familyKey）；
 *   `variant_hidden`、`variant_count`、`variant_bytes` 由触发器维护（见 ImageVariantSql）。
 * - `status`：active 在图库；thumbnail_trash 是 QQ 缩略图；archived 是归档后不在图库显示的；missing 是文件已不在。
 * - `is_protected`：归档，按整个家族设置，任何清理都不会删除。
 */
@Entity(
    tableName = "images",
    indices = [
        // 扫描按目录前缀做范围查找；唯一约束保证同一路径不会重复入库
        Index(value = ["path"], unique = true),
        Index("variant_group"),
        Index("status"),
        // 图库合并显示的清单只读索引。variant_hidden 放在最前，按状态统计的查询才不会误用它
        Index("variant_hidden", "status", "mtime"),
        Index("variant_hidden", "status", "variant_bytes"),
        // 统计只读这个索引；往统计里加列时要一起加进来，缺一列就要逐张查表
        Index(
            "status", "source_type", "mtime", "variant_hidden", "is_protected", "date_bucket", "size", "variant_bytes", "deleted_at",
            name = "index_images_stats",
        ),
    ]
)
data class ImageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,

    @ColumnInfo(name = "path") val path: String,
    @ColumnInfo(name = "source_type") val sourceType: String,
    @ColumnInfo(name = "size") val size: Long,
    @ColumnInfo(name = "variant_group") val variantGroup: Long? = null,
    // 家族里的其他版本，合并显示时隐藏
    @ColumnInfo(name = "variant_hidden", defaultValue = "0") val variantHidden: Boolean = false,
    // 代表图记录家族的版本数，至少 2 个才记
    @ColumnInfo(name = "variant_count", defaultValue = "0") val variantCount: Int = 0,
    @ColumnInfo(name = "variant_bytes", defaultValue = "0") val variantBytes: Long = size,
    @ColumnInfo(name = "mtime") val mtime: Long,
    // 本地日期：年 × 1000 + 当年第几天，与 strftime 的 localtime 口径一致
    @ColumnInfo(name = "date_bucket", defaultValue = "0") val dateBucket: Long = dayKey(mtime),
    @ColumnInfo(name = "first_seen") val firstSeen: Long,
    @ColumnInfo(name = "last_seen") val lastSeen: Long,

    @ColumnInfo(name = "mime") val mime: String,
    @ColumnInfo(name = "width") val width: Int,
    @ColumnInfo(name = "height") val height: Int,
    @ColumnInfo(name = "is_animated") val isAnimated: Boolean = false,

    @ColumnInfo(name = "status") val status: String = "active",
    /** 已归档 */
    @ColumnInfo(name = "is_protected") val isArchived: Boolean = false,
    /** 原图压缩：0 未处理 / 1 已压缩 / 2 无需压缩（见 OriginalCompressor） */
    @ColumnInfo(name = "optimized", defaultValue = "0") val optimized: Int = 0,

    // 永久删除的时间，「今日已清理」用
    @ColumnInfo(name = "deleted_at") val deletedAt: Long? = null,
) {
    val filename: String get() = path.substringAfterLast('/')

    fun isSameFile(diskSize: Long, diskMtime: Long): Boolean = isSameFile(size, mtime, lastSeen, diskSize, diskMtime)
}
