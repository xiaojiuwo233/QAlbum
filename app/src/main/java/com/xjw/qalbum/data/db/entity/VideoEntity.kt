package com.xjw.qalbum.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.xjw.qalbum.domain.model.dayKey

/** 视频页的视频，打开视频页时扫描入库。[durationMs] 小于 0 表示还没读，0 表示读不出来 */
@Entity(
    tableName = "videos",
    indices = [
        Index(value = ["path"], unique = true),
        Index("source", "mtime"),
        Index("size"),
    ],
)
data class VideoEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "path") val path: String,
    /** [SOURCE_CHAT] / [SOURCE_FILE] */
    @ColumnInfo(name = "source") val source: String,
    @ColumnInfo(name = "size") val size: Long,
    @ColumnInfo(name = "mtime") val mtime: Long,
    /** 本地日期，口径与图片表相同 */
    @ColumnInfo(name = "date_bucket") val dateBucket: Long = dayKey(mtime),
    @ColumnInfo(name = "duration_ms") val durationMs: Long = -1,
    /** 按显示方向，已按旋转换过宽高 */
    @ColumnInfo(name = "width") val width: Int = 0,
    @ColumnInfo(name = "height") val height: Int = 0,
    /** 最近一次扫描看到它的时间 */
    @ColumnInfo(name = "seen_at") val seenAt: Long,
) {
    val filename: String get() = path.substringAfterLast('/')

    companion object {
        const val SOURCE_CHAT = "chat"
        const val SOURCE_FILE = "file"
    }
}
