package com.xjw.qalbum.ui.common

import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.service.cleanup.PictureDeleteResult
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.ln
import kotlin.math.pow

/** 规则页与聊天来源页共用 */
internal const val SHARE_FAILED = "分享失败：文件已变化或无法访问"

// 格式化对象只在主线程使用

private val dateTimeFormatter = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
private val secondsFormatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
private val titleFormatter = SimpleDateFormat("yyyy年M月d日 HH:mm", Locale.CHINA)
private val monthDayFormatter = SimpleDateFormat("M月d日", Locale.CHINA)
private val fullDayFormatter = SimpleDateFormat("yyyy年M月d日", Locale.CHINA)

/** 如 12.3 KB、1.5 MB */
fun formatBytes(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    val exp = (ln(bytes.toDouble()) / ln(1024.0)).toInt().coerceIn(1, units.size)
    val value = bytes / 1024.0.pow(exp)
    return String.format(Locale.ROOT, "%.1f %s", value, units[exp - 1])
}

/** 一万以上缩写，如 1.2万 */
fun formatCount(n: Int): String =
    if (n >= 10_000) String.format(Locale.ROOT, "%.1f万", n / 10_000f) else n.toString()

/** 带千分位，如 12,345 */
fun formatCountExact(n: Int): String = String.format(Locale.ROOT, "%,d", n)

/** 确认框里的数量，如「共 1,234 张，56.7 MB」；[single] 为只选了一张，只写大小。[bytes] 还没算出来时为 null */
fun amountText(count: Int, bytes: Long?, single: Boolean = false): String =
    listOfNotNull(if (single) null else "共 ${formatCountExact(count)} 张", bytes?.let(::formatBytes)).joinToString("，")

/** 兼容秒与毫秒 */
fun normalizeEpochMillis(time: Long): Long = if (time in 1 until 1_000_000_000_000L) time * 1000 else time

fun formatDateTime(time: Long): String = dateTimeFormatter.format(Date(normalizeEpochMillis(time)))

fun formatDateTimeSeconds(time: Long): String = secondsFormatter.format(Date(normalizeEpochMillis(time)))

/** 如 2026年10月6日 14:30 */
fun formatTitleDate(time: Long): String = titleFormatter.format(Date(normalizeEpochMillis(time)))

/** 今天、昨天、10月6日，往年带年份 */
fun formatRelativeDay(time: Long): String {
    if (time <= 0) return "未知"
    val ms = normalizeEpochMillis(time)
    val target = Calendar.getInstance().apply { timeInMillis = ms }
    val today = Calendar.getInstance()
    val yesterday = (today.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
    fun Calendar.sameDay(other: Calendar) =
        get(Calendar.YEAR) == other.get(Calendar.YEAR) && get(Calendar.DAY_OF_YEAR) == other.get(Calendar.DAY_OF_YEAR)
    return when {
        target.sameDay(today) -> "今天"
        target.sameDay(yesterday) -> "昨天"
        target.get(Calendar.YEAR) == today.get(Calendar.YEAR) -> monthDayFormatter.format(Date(ms))
        else -> fullDayFormatter.format(Date(ms))
    }
}

fun sourceLabel(sourceType: String): String = when (sourceType) {
    "chatimg" -> "img"
    "chatraw" -> "raw"
    "chatthumb" -> "thumb"
    else -> sourceType.ifBlank { "其他" }
}

/** 如 1080×1920 · 1.2 MB */
fun imageMeta(image: ImageEntity): String {
    val dimensions = if (image.width > 0 && image.height > 0) "${image.width}×${image.height}" else "未知尺寸"
    return "$dimensions · ${formatBytes(image.size)}"
}

/** 保存到相册的结果；[trashed] 为随后移入回收站的结果，没有要求时为 null */
fun saveResultText(total: Int, saved: Int, trashed: PictureDeleteResult?): String = buildString {
    append("已保存 $saved 张")
    if (trashed != null) append("，移入回收站 ${trashed.selectedProcessed} 张${trashed.leftover()}")
    if (saved < total) append("；${total - saved} 张保存失败").append(if (trashed != null) "，未移入回收站" else "")
}
