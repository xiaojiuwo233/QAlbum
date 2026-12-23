package com.xjw.qalbum.log

import android.util.Log
import java.io.PrintWriter
import java.io.StringWriter
import kotlin.system.exitProcess

/** 未捕获的异常先写进日志并立即落盘，再脱敏后交给原来的处理器。原生崩溃捕获不到，只能靠 [LogcatCapture] */
object CrashHandler {

    fun install(forUpload: (Throwable) -> Throwable = { it }) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                AppLog.log(
                    Log.ASSERT,
                    "CRASH",
                    "FATAL: 未捕获异常 @线程 '${thread.name}'\n$sw",
                )
                AppLog.flushBlocking(timeoutMs = 3000)
            }
            if (previous != null) {
                previous.uncaughtException(thread, runCatching { forUpload(throwable) }.getOrDefault(throwable))
            } else {
                exitProcess(2)
            }
        }
    }
}
