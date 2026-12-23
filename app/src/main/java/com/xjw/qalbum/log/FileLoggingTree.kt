package com.xjw.qalbum.log

import timber.log.Timber

/** 把 Timber 日志写进 [AppLog]。不输出到 logcat，否则会与 [LogcatCapture] 重复 */
class FileLoggingTree : Timber.Tree() {
    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        // 堆栈已由 Timber 拼进内容
        AppLog.log(priority, tag, message)
    }
}
