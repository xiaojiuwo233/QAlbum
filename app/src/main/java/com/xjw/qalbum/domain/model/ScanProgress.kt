package com.xjw.qalbum.domain.model

/** 扫描进度事件，供 UI 层订阅显示 */
sealed class ScanProgress {
    /** 初始化中（统计总文件数） */
    data class Enumerating(val total: Int) : ScanProgress()

    /** 正在写入索引 */
    data class Indexing(val processed: Int, val total: Int) : ScanProgress()

    /** 扫描完成；[skipped] 是读不了（当前访问方式没有权限）而跳过的目录数，这些目录的索引原样保留 */
    data class Done(val total: Int, val skipped: Int = 0) : ScanProgress() {
        /** 接在结果后面的说明，没有跳过时为空 */
        val skippedNote: String get() = if (skipped > 0) "，跳过 $skipped 个读不了的目录" else ""
    }

    /** 扫描出错；[code] 是统计用的原因代码（不含路径），出异常时为异常类名 */
    data class Failed(val reason: String, val code: String = "error") : ScanProgress() {
        /** 要用户动手（授权、改图片目录、换访问方式）才会好的失败：自动扫描马上重试也一样 */
        val needsUser: Boolean get() = code in NEEDS_USER
    }

    /** 用户主动取消（区别于 Failed，不作为错误展示） */
    object Cancelled : ScanProgress()
}

/** 见 ScanPipeline：没填目录、没授权、没有读取权限、目录下没有 chatimg 等子目录 */
private val NEEDS_USER = setOf("no_path", "no_access", "permission_denied", "no_source_dirs")
