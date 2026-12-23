package com.xjw.qalbum.data.db

import androidx.sqlite.db.SupportSQLiteQuery
import com.xjw.qalbum.data.paging.gridQuery
import com.xjw.qalbum.domain.model.SourceSort
import com.xjw.qalbum.domain.model.TimelineSection

/** 视频页的查询：source 为 null 时不按来源筛选；日期按文件修改时间，大小另有一套分组 */
object VideoSql {

    /** 网格的有序清单 */
    fun index(sort: SourceSort, source: String?): SupportSQLiteQuery = gridQuery(
        "videos" + if (source == null) "" else " WHERE source = ?",
        listOfNotNull(source), sort, id = "id", time = "mtime", bytes = "size",
    )

    // ---- 大小分组：视频大多在 10 MB 以上，分得比图片粗 ----

    private const val MB = 1024L * 1024L

    /** 每组的下限（MB），从大到小 */
    private val LOWER_MB = longArrayOf(1024, 500, 200, 100, 50, 20, 10, 5, 1, 0)

    /** 所在组的下限（MB） */
    fun sizeBucket(size: Long): Long = LOWER_MB.first { size >= it * MB }

    /** 组的区间 [low, high) */
    fun sizeSection(bucket: Long): TimelineSection.Size {
        val index = LOWER_MB.indexOf(bucket).coerceAtLeast(0)
        val high = if (index == 0) Long.MAX_VALUE else LOWER_MB[index - 1] * MB
        return TimelineSection.Size(bucket * MB, high)
    }

    fun sizeLabel(bucket: Long): String {
        val index = LOWER_MB.indexOf(bucket).coerceAtLeast(0)
        return when {
            index == 0 -> "1 GB 以上"
            bucket == 0L -> "1 MB 以下"
            LOWER_MB[index - 1] == 1024L -> "$bucket MB – 1 GB"
            else -> "$bucket–${LOWER_MB[index - 1]} MB"
        }
    }
}
