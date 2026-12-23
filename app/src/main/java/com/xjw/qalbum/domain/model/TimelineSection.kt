package com.xjw.qalbum.domain.model

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 网格一个分组覆盖的范围 */
sealed interface TimelineSection {
    /** 排序键（时间或大小）在不在这一组里 */
    operator fun contains(value: Long): Boolean

    /** 某一天：本地时间 [from, until)，毫秒 */
    data class Day(val from: Long, val until: Long) : TimelineSection {
        override fun contains(value: Long) = value in from until until
    }

    /** 某个大小区间：[low, high)，字节 */
    data class Size(val low: Long, val high: Long) : TimelineSection {
        override fun contains(value: Long) = value in low until high
    }
}

// ---- 日期分组 ----

/** 日期分组键：year * 1000 + dayOfYear（本地时区），与库里 date_bucket 列同一口径 */
fun dayKey(timestampMs: Long): Long = dayKey(localDate(timestampMs))

private fun dayKey(day: LocalDate): Long = day.year * 1000L + day.dayOfYear

private fun localDate(timestampMs: Long): LocalDate = Instant.ofEpochMilli(timestampMs).atZone(ZoneId.systemDefault()).toLocalDate()

/** 时间戳所在的分组：键与范围（本地自然日 [0 点, 次日 0 点)） */
fun dayGroup(timestampMs: Long): Pair<Long, TimelineSection.Day> {
    val zone = ZoneId.systemDefault()
    val day = localDate(timestampMs)
    fun start(date: LocalDate) = date.atStartOfDay(zone).toInstant().toEpochMilli()
    return dayKey(day) to TimelineSection.Day(start(day), start(day.plusDays(1)))
}

// ---- 大小分组 ----
// ≥10MB 合并为一组；1~9MB 每 1MB；100KB~1MB 每 100KB；10KB~100KB 每 10KB；<10KB 合并为一组。
// 键用互不重叠的数值区间，保证相邻组判定唯一。

private const val MB = 1024L * 1024L
private const val HUNDRED_KB = 100L * 1024L
private const val TEN_KB = 10L * 1024L

fun sizeBucketId(size: Long): Long = when {
    size >= 10 * MB -> 100000L                       // 10MB 以上
    size >= MB -> 10000L + (size / MB)               // 1~9MB → 10001..10009
    size >= HUNDRED_KB -> 1000L + (size / HUNDRED_KB) // 100KB~1MB → 1001..1010
    size >= TEN_KB -> 100L + (size / TEN_KB)         // 10KB~100KB → 101..109
    else -> 0L                                       // <10KB
}

/** 大小分组的区间 [low, high)，与 [sizeBucketId] 一一对应 */
fun sizeBucketSection(bucket: Long): TimelineSection.Size = when {
    bucket >= 100000L -> TimelineSection.Size(10 * MB, Long.MAX_VALUE)
    bucket >= 10000L -> (bucket - 10000L).let { TimelineSection.Size(it * MB, (it + 1) * MB) }
    bucket >= 1000L -> (bucket - 1000L).let { TimelineSection.Size(it * HUNDRED_KB, minOf((it + 1) * HUNDRED_KB, MB)) }
    bucket >= 100L -> (bucket - 100L).let { TimelineSection.Size(it * TEN_KB, (it + 1) * TEN_KB) }
    else -> TimelineSection.Size(0, TEN_KB)
}
