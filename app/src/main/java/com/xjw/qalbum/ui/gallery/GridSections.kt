package com.xjw.qalbum.ui.gallery

import com.xjw.qalbum.domain.model.TimelineSection
import com.xjw.qalbum.domain.model.sizeBucketId
import com.xjw.qalbum.domain.model.sizeBucketSection
import com.xjw.qalbum.ui.components.ScrollDirectory
import java.time.LocalDate

/** 大小分组的规则，视频另有一套 */
internal interface SizeBucketing {
    fun bucketOf(size: Long): Long
    fun labelOf(bucket: Long): String
    fun sectionOf(bucket: Long): TimelineSection.Size
}

internal object ImageSizeBuckets : SizeBucketing {
    override fun bucketOf(size: Long): Long = sizeBucketId(size)
    override fun labelOf(bucket: Long): String = sizeBucketLabel(sizeBucketSection(bucket).low)
    override fun sectionOf(bucket: Long): TimelineSection.Size = sizeBucketSection(bucket)
}

/** [key] 同 date_bucket */
private fun dateOf(key: Long): LocalDate = LocalDate.ofYearDay((key / 1000).toInt(), (key % 1000).toInt())

internal fun dayLabel(key: Long): String {
    val day = dateOf(key)
    val today = LocalDate.now()
    return when (day) {
        today -> "今天"
        today.minusDays(1) -> "昨天"
        else -> dateLabel(day)
    }
}

private fun dateLabel(day: LocalDate) = "${day.year}年${day.monthValue}月${day.dayOfMonth}日"

// 快速滚动条的目录，[counts] 为分组键与张数，按显示顺序

/** 日期目录。刻度跨年时为年份，只有一年时为月份 */
internal fun dateDirectory(counts: Map<Long, Int>): ScrollDirectory {
    val severalYears = counts.keys.distinctBy { it / 1000 }.size > 1
    var previousMark: String? = null
    return ScrollDirectory(
        counts.map { (key, count) ->
            val day = dateOf(key)
            val mark = if (severalYears) "${day.year}" else "${day.monthValue}月"
            ScrollDirectory.Entry(count, dateLabel(day), mark.takeIf { it != previousMark }, group = key).also { previousMark = mark }
        },
    )
}

/** 大小目录，MB 级的组作为刻度 */
internal fun sizeDirectory(counts: Map<Long, Int>, buckets: SizeBucketing = ImageSizeBuckets): ScrollDirectory {
    var belowMegabyte = false
    return ScrollDirectory(
        counts.map { (bucket, count) ->
            val mark = when {
                buckets.sectionOf(bucket).low >= BYTES_MB -> buckets.labelOf(bucket)
                !belowMegabyte -> "1 MB 以下".also { belowMegabyte = true }
                else -> null
            }
            ScrollDirectory.Entry(count, buckets.labelOf(bucket), mark, group = bucket)
        },
    )
}

private const val BYTES_MB = 1024L * 1024L
private const val BYTES_100KB = 100L * 1024L
private const val BYTES_10KB = 10L * 1024L

internal fun sizeBucketLabel(size: Long): String = when {
    size >= 10 * BYTES_MB -> "10 MB 以上"
    size >= BYTES_MB -> "${size / BYTES_MB} MB"
    size >= BYTES_100KB -> "${(size / BYTES_100KB) * 100} KB"
    size >= BYTES_10KB -> "${(size / BYTES_10KB) * 10} KB"
    else -> "10 KB 以下"
}
