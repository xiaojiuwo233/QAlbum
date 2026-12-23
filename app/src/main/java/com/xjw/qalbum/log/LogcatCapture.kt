package com.xjw.qalbum.log

import android.os.Process
import kotlin.concurrent.thread

/**
 * 把本进程的 logcat 写进 [AppLog]，记录不经过 Timber 的第三方库与系统日志。
 * 只在 release 启动：release 的 Timber 不输出到 logcat，两边不会重复。读不到时稍后重试
 */
object LogcatCapture {

    @Volatile private var started = false

    fun start() {
        if (started) return
        started = true
        thread(name = "logcat-mirror", isDaemon = true) { runLoop() }
    }

    private fun runLoop() {
        val pid = Process.myPid().toString()
        var attempts = 0
        // 上次读到的时间，重启 logcat 时从这里继续，否则历史会重复写入
        var sinceTime: String? = null
        while (attempts < MAX_ATTEMPTS && !Thread.currentThread().isInterrupted) {
            try {
                val cmd = mutableListOf("logcat", "-v", "threadtime")
                val since = sinceTime
                when {
                    // 第一次启动时保留历史
                    since != null -> { cmd += "-T"; cmd += since }
                    attempts > 0 -> { cmd += "-T"; cmd += "1" }
                }
                cmd += listOf("--pid", pid) + QUIET_TAGS + "*:V"
                val process = ProcessBuilder(cmd).redirectErrorStream(true).start()

                val startedAt = System.currentTimeMillis()
                process.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (line.isEmpty() || line.startsWith("---------")) continue
                        AppLog.ingestLogcatLine(line)
                        if (line.length >= TIMESTAMP_LEN && line[2] == '-' && line[5] == ' ') {
                            sinceTime = line.substring(0, TIMESTAMP_LEN)
                        }
                    }
                }
                // logcat 结束后重试；已正常运行一段时间的不算失败，重新计数
                if (System.currentTimeMillis() - startedAt >= HEALTHY_RUN_MS) attempts = 0 else attempts++
            } catch (ie: InterruptedException) {
                return
            } catch (_: Throwable) {
                attempts++
            }
            try {
                Thread.sleep(RETRY_DELAY_MS)
            } catch (ie: InterruptedException) {
                return
            }
        }
    }

    /** 不记录的系统日志：部分系统每解码一张 JPEG 就输出两行，会很快冲掉有用的内容 */
    private val QUIET_TAGS = listOf("SkJpegCodec:S", "SkJpegEncoder:S", "SkPngCodec:S", "SkPngEncoder:S", "SkWebpCodec:S", "skia:W", "libc:E")

    private const val MAX_ATTEMPTS = 8
    private const val RETRY_DELAY_MS = 1500L

    /** 运行超过这么久就算正常 */
    private const val HEALTHY_RUN_MS = 60_000L

    /** 行首时间的长度 */
    private const val TIMESTAMP_LEN = 18
}
