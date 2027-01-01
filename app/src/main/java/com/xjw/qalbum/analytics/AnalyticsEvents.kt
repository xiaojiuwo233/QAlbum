package com.xjw.qalbum.analytics

import kotlin.math.roundToLong

/*
 * 全部统计事件。通用参数：from 入口，mode 方式，trigger 手动或自动，result 结果，error 异常类名，
 * count 数量，success / failed / skipped 其中成功、失败、跳过的，duration_ms 耗时，*_mb 大小。
 */

// ---- 扫描 ----

/**
 * [mode]：incremental / full / verify；[result]：ok / partial（有目录跳过）/ failed / cancelled；[reason] 失败原因的代码；
 * [skipped] 读不了的目录数，[unreadable] 另外读不了的图片数
 */
fun Analytics.scanFinished(
    mode: String, automatic: Boolean, result: String, durationMs: Long, updated: Int?, reason: String?, skipped: Int?, unreadable: Int?,
) = event(
    "scan", "mode" to mode, "trigger" to trigger(automatic), "result" to result, "duration_ms" to durationMs, "count" to updated,
    "reason" to reason, "skipped" to skipped, "unreadable" to unreadable,
)

/**
 * [mode]：full / incremental；[result]：ok / partial / failed / cancelled；[stage] 失败的步骤；
 * [forceStopped] 是强制停止 QQ 后再读的
 */
fun Analytics.chatRead(
    automatic: Boolean, mode: String, result: String, durationMs: Long, copyMs: Long, importMs: Long, linkMs: Long,
    accounts: Int, failedAccounts: Int, pictures: Int, stage: String?, error: Throwable?, forceStopped: Boolean,
) = event(
    "chat_read", "trigger" to trigger(automatic), "mode" to mode, "result" to result, "duration_ms" to durationMs,
    "copy_ms" to copyMs, "import_ms" to importMs, "link_ms" to linkMs, "accounts" to accounts, "failed" to failedAccounts,
    "count" to pictures, "stage" to stage, "error" to errorName(error), "force_stop" to forceStopped,
)

// ---- 原图压缩 ----

/** [count] 压的张数，[success] 能压的，[originalBytes] 与 [savedBytes] 是它们原来的大小与能省下的 */
fun Analytics.compressPreview(
    count: Int, success: Int, eligible: Int, quality: Int, maxSide: Int, durationMs: Long, originalBytes: Long, savedBytes: Long,
) = event(
    "compress_preview", "count" to count, "success" to success, "total" to eligible, "quality" to quality, "max_side" to maxSide,
    "duration_ms" to durationMs, "original_mb" to mb(originalBytes), "saved_mb" to mb(savedBytes),
)

/** [from]：compare 对比后应用，direct 没有对比，rest 对比后的其余图片 */
fun Analytics.compressed(
    from: String, count: Int, success: Int, failed: Int, skipped: Int, savedBytes: Long, durationMs: Long,
    quality: Int, maxSide: Int, keepOriginal: Boolean?, result: String = "ok",
) = event(
    "compress", "from" to from, "count" to count, "success" to success, "failed" to failed, "skipped" to skipped,
    "saved_mb" to mb(savedBytes), "duration_ms" to durationMs, "quality" to quality, "max_side" to maxSide,
    "keep_original" to keepOriginal, "result" to result,
)

fun Analytics.compressDiscarded(count: Int, quality: Int) = event("compress_discard", "count" to count, "quality" to quality)

fun Analytics.originalsRestored(from: String, count: Int, success: Int) =
    event("original_restore", "from" to from, "count" to count, "success" to success)

/** [scope]：selected / all / expired */
fun Analytics.originalsDeleted(scope: String, count: Int) = event("original_delete", "scope" to scope, "count" to count)

// ---- 删除、回收站、归档 ----

/** [from]：gallery / archive / detail / chat / chat_scope / rule / schedule；[count] 选中的张数，[success] 处理了的 */
fun Analytics.deleted(
    from: String, permanent: Boolean, count: Int, success: Int, skipped: Int, failed: Int, bytes: Long, durationMs: Long,
    rule: String? = null, result: String = "ok",
) = event(
    "delete", "from" to from, "method" to if (permanent) "permanent" else "trash", "count" to count, "success" to success,
    "skipped" to skipped, "failed" to failed, "size_mb" to mb(bytes), "duration_ms" to durationMs, "rule" to rule?.let(::ruleKey),
    "result" to result,
)

/** [conflicts] 原位置已有文件的，[keepExisting] 选了保留现有的文件 */
fun Analytics.trashRestored(count: Int, success: Int, conflicts: Int, archive: Boolean, keepExisting: Boolean, durationMs: Long) = event(
    "trash_restore", "count" to count, "success" to success, "conflicts" to conflicts, "archive" to archive,
    "keep_existing" to keepExisting, "duration_ms" to durationMs,
)

/** [scope]：selected / all / expired */
fun Analytics.trashPurged(scope: String, count: Int, success: Int, bytes: Long?, durationMs: Long) = event(
    "trash_purge", "scope" to scope, "count" to count, "success" to success, "size_mb" to bytes?.let(::mb), "duration_ms" to durationMs,
)

/** [from]：gallery / detail / rule / chat / chat_scope */
fun Analytics.archived(from: String, add: Boolean, count: Int) =
    event("archive", "from" to from, "action" to if (add) "add" else "remove", "count" to count)

// ---- 保存、分享 ----

/** [kind]：image / video；[thenTrash] 保存后移入回收站 */
fun Analytics.savedToAlbum(from: String, kind: String, count: Int, success: Int, thenTrash: Boolean = false) =
    event("save_to_album", "from" to from, "kind" to kind, "count" to count, "success" to success, "then_trash" to thenTrash)

fun Analytics.shared(openWith: Boolean, ok: Boolean) =
    event(if (openWith) "open_with" else "share", "result" to if (ok) "ok" else "failed")

// ---- 清理页的其他功能 ----

fun Analytics.qqCacheCleared(dirs: Int, files: Long, bytes: Long, failed: Long, refused: Int, durationMs: Long) = event(
    "qq_cache_clear", "count" to dirs, "files" to files, "size_mb" to mb(bytes), "failed" to failed, "refused" to refused,
    "duration_ms" to durationMs,
)

fun Analytics.videoScanned(found: Int, includeFiles: Boolean, durationMs: Long, ok: Boolean) = event(
    "video_scan", "count" to found, "include_files" to includeFiles, "duration_ms" to durationMs, "result" to if (ok) "ok" else "no_access",
)

fun Analytics.videosDeleted(count: Int, success: Int, failed: Int, bytes: Long, durationMs: Long) = event(
    "video_delete", "count" to count, "success" to success, "failed" to failed, "size_mb" to mb(bytes), "duration_ms" to durationMs,
)

/** [result]：ok / nothing / skipped（没有文件访问） */
fun Analytics.scheduledCleanup(rules: Int, moved: Int, bytes: Long, result: String) =
    event("scheduled_cleanup", "rules" to rules, "count" to moved, "size_mb" to mb(bytes), "result" to result)

// ---- 存储空间、更新、引导 ----

/** [result]：ok / busy / cancelled / failed */
fun Analytics.databaseSlimmed(result: String, savedBytes: Long, durationMs: Long) =
    event("db_slim", "result" to result, "saved_mb" to mb(savedBytes), "duration_ms" to durationMs)

/** [kind]：images / logs */
fun Analytics.cacheCleared(kind: String, bytes: Long) = event("cache_clear", "kind" to kind, "size_mb" to mb(bytes))

/** [result]：available / latest / failed */
fun Analytics.updateChecked(automatic: Boolean, result: String) = event("update_check", "trigger" to trigger(automatic), "result" to result)

/** [action]：download / later */
fun Analytics.updateDialog(action: String) = event("update_dialog", "action" to action)

fun Analytics.onboardingDone(scan: Boolean, accessMode: String, accessReady: Boolean) =
    event("onboarding_complete", "scan" to scan, "mode" to accessMode, "ready" to accessReady)

/** [confirmed]：开启或取消 */
fun Analytics.advancedRisk(confirmed: Boolean) = event("advanced_risk", "action" to if (confirmed) "confirm" else "cancel")

fun Analytics.chatIndexCleared() = event("chat_index_clear")

// ---- 直接访问 ----

/** [via]：permission 存储权限 / folder 目录选择页；[result]：granted / refused / wrong_folder */
fun Analytics.directRequested(via: String, result: String) = event("direct_request", "via" to via, "result" to result)

/** 每次启动后同一种失败只记一次；[operation]：list / stat / open / write / rename / delete */
fun Analytics.directFailed(operation: String, error: Throwable) =
    event("direct_failure", "operation" to operation, "error" to errorName(error))

// ---- 工具 ----

fun mb(bytes: Long): Double = (bytes / 1_048_576.0 * 100).roundToLong() / 100.0

fun elapsedMs(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000

fun onOff(enabled: Boolean): String = if (enabled) "on" else "off"

private fun trigger(automatic: Boolean) = if (automatic) "auto" else "manual"

private fun errorName(error: Throwable?): String? = error?.javaClass?.simpleName

/** 按时间清理的规则只记 range */
fun ruleKey(id: String): String = if (id.startsWith("range:")) "range" else id

/** 按数量分档，不记确切的数 */
fun countBucket(count: Int): String = when {
    count <= 0 -> "0"
    count < 1_000 -> "<1k"
    count < 10_000 -> "1k-10k"
    count < 50_000 -> "10k-50k"
    count < 200_000 -> "50k-200k"
    count < 1_000_000 -> "200k-1m"
    else -> ">1m"
}

/** 路由对应的页面名，不带参数。清理页的子页与首次引导在页面里自己记，这里为 null */
fun screenName(route: String): String? = when {
    route == "cleanup" || route == "onboarding" -> null
    route.startsWith("archive/image/") -> "archive_image"
    route.startsWith("image/") -> "image"
    route == "qq-sources" -> "chat_sources"
    route.startsWith("qq-sources/") -> "chat_source"
    else -> route.substringBefore('/').replace('-', '_')
}
