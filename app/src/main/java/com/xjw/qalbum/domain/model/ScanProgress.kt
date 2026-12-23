package com.xjw.qalbum.domain.model

/** 扫描进度 */
sealed class ScanProgress {
    /** 正在列目录 */
    data class Enumerating(val total: Int) : ScanProgress()

    /** 正在处理图片 */
    data class Indexing(val processed: Int, val total: Int) : ScanProgress()

    /** [skipped] 是读不了而跳过的目录数，它们的索引不变 */
    data class Done(val total: Int, val skipped: Int = 0) : ScanProgress() {
        val skippedNote: String get() = if (skipped > 0) "，跳过 $skipped 个无法读取的目录" else ""
    }

    /** [code] 是统计用的原因代码，出异常时为异常类名 */
    data class Failed(val reason: String, val code: String = "error") : ScanProgress() {
        /** 需要用户处理的失败，自动重试没有意义 */
        val needsUser: Boolean get() = code in NEEDS_USER
    }

    /** 用户取消，不算失败 */
    object Cancelled : ScanProgress()
}

/** 没填目录、没授权、没有读取权限、目录下没有图片来源 */
private val NEEDS_USER = setOf("no_path", "no_access", "permission_denied", "no_source_dirs")
