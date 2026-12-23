package com.xjw.qalbum.domain.model

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 网格一个分组的范围 */
sealed interface TimelineSection {
    operator fun contains(value: Long): Boolean

    /** 一天：[from, until)，毫秒 */
    data class Day(val from: Long, val until: Long) : TimelineSection {
        override fun contains(value: Long) = value in from until until
    }

    /** 一段大小：[low, high)，字节 */
    data class Size(val low: Long, val high: Long) : TimelineSection {
        override fun contains(value: Long) = value in low until high
    }
}

// ---- 日期分组 ----

/** 年 × 1000 + 当年第几天，与库里的 date_bucket 相同 */
fun dayKey(timestampMs: Long): Long = dayKey(localDate(timestampMs))

private fun dayKey(day: LocalDate): Long = day.year * 1000L + day.dayOfYear

private fun localDate(timestampMs: Long): LocalDate = Instant.ofEpochMilli(timestampMs).atZone(ZoneId.systemDefault()).toLocalDate()

/** 时间所在的分组与范围 */
fun dayGroup(timestampMs: Long): Pair<Long, TimelineSection.Day> {
    val zone = ZoneId.systemDefault()
    val day = localDate(timestampMs)
    fun start(date: LocalDate) = date.atStartOfDay(zone).toInstant().toEpochMilli()
    return dayKey(day) to TimelineSection.Day(start(day), start(day.plusDays(1)))
}

// ---- 大小分组 ----
// 10 MB 以上一组，1–9 MB 每 1 MB，100 KB–1 MB 每 100 KB，10–100 KB 每 10 KB，10 KB 以下一组

private const val MB = 1024L * 1024L
private const val HUNDRED_KB = 100L * 1024L
private const val TEN_KB = 10L * 1024L

fun sizeBucketId(size: Long): Long = when {
    size >= 10 * MB -> 100000L
    size >= MB -> 10000L + (size / MB)
    size >= HUNDRED_KB -> 1000L + (size / HUNDRED_KB)
    size >= TEN_KB -> 100L + (size / TEN_KB)
    else -> 0L
}

/** 大小分组的范围，与 [sizeBucketId] 对应 */
fun sizeBucketSection(bucket: Long): TimelineSection.Size = when {
    bucket >= 100000L -> TimelineSection.Size(10 * MB, Long.MAX_VALUE)
    bucket >= 10000L -> (bucket - 10000L).let { TimelineSection.Size(it * MB, (it + 1) * MB) }
    bucket >= 1000L -> (bucket - 1000L).let { TimelineSection.Size(it * HUNDRED_KB, minOf((it + 1) * HUNDRED_KB, MB)) }
    bucket >= 100L -> (bucket - 100L).let { TimelineSection.Size(it * TEN_KB, (it + 1) * TEN_KB) }
    else -> TimelineSection.Size(0, TEN_KB)
}
