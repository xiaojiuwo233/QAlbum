package com.xjw.qalbum.log

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.RandomAccessFile
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 应用日志：Timber、镜像的 logcat 与崩溃信息统一写入文件，并在内存里保留最近一段供查看。
 *
 * - 按大小轮转，重启后继续追加，并把上次的末尾读回内存；
 * - 写入都在 [handler] 线程，行格式与 logcat 的 threadtime 相同；
 * - 没开 [detailed] 时，写入、读回与导出前都经 [LogRedactor] 脱敏。
 *
 * 在 App.onCreate 最早期用 [init] 初始化，不走依赖注入。
 */
object AppLog {

    private const val MAX_FILE_BYTES = 2L * 1024 * 1024      // 单个文件的上限
    private const val MAX_ROTATED_FILES = 4                  // 保留的历史文件数
    private const val RING_CAPACITY = 5000                   // 内存里保留的条数
    private const val SEED_TAIL_BYTES = 512L * 1024          // 启动时读回的字节数
    private const val FLUSH_DELAY_MS = 200L                  // 写入后合并刷盘的延迟
    private const val ROTATE_RETRY_BACKOFF_MS = 30_000L      // 轮转失败后隔这么久再试

    private const val CURRENT_NAME = "app.log"
    private const val EXPORT_PREFIX = "qalbum-log-"
    private const val EXPORT_TTL_MS = 24L * 60 * 60 * 1000
    /** 「下载」里存放导出日志的目录 */
    const val DOWNLOADS_FOLDER = "QAlbum"
    private val TIME_FORMAT = ThreadLocal.withInitial {
        SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }
    private val FULL_TIME_FORMAT = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    }
    // 日期 PID TID 级别 TAG: 内容
    private val LINE_REGEX =
        Regex("""^(\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3})\s+(\d+)\s+(\d+)\s+([VDIWEAF])\s+(.*)$""")
    private val PARSE_FORMAT = ThreadLocal.withInitial {
        // logcat 的时间没有年份，补上当前年份
        SimpleDateFormat("yyyy MM-dd HH:mm:ss.SSS", Locale.US)
    }

    @Volatile private var initialized = false
    private lateinit var appContext: Context
    private lateinit var logDir: File
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null

    // 只在 handler 线程访问
    private var writer: BufferedWriter? = null
    private var currentBytes = 0L
    // 磁盘写满时轮转会失败，隔一段时间再试
    private var rotateRetryAt = 0L
    private val flushRunnable = Runnable { runCatching { writer?.flush() } }

    private val ring = ArrayDeque<LogEntry>(RING_CAPACITY)
    private val _version = MutableStateFlow(0L)
    /** 每写一条加一，查看页据此刷新 */
    val version: StateFlow<Long> = _version

    /** 可重复调用 */
    fun init(context: Context) {
        if (initialized) return
        initialized = true
        appContext = context.applicationContext
        logDir = File(appContext.filesDir, "logs").apply { mkdirs() }
        handlerThread = HandlerThread("AppLog").apply { start() }
        handler = Handler(handlerThread!!.looper)
        handler?.post {
            openWriter()
            seedRingFromDisk()
        }
    }

    /** 详细日志：开启后原样记录 uid 与 QQ 数据库路径等，默认关闭 */
    @Volatile
    var detailed: Boolean = false
        private set

    fun setDetailed(enabled: Boolean) {
        if (detailed == enabled) return
        detailed = enabled
        // 关闭时把内存里原样记下的也脱敏，文件里的在导出时处理
        if (!enabled) handler?.post {
            synchronized(ring) {
                val redacted = ring.map { it.copy(message = LogRedactor.redact(it.message)) }
                ring.clear()
                ring.addAll(redacted)
            }
            _version.value = _version.value + 1
        }
    }

    // ---- 写入 ----

    fun log(priority: Int, tag: String?, message: String) {
        if (!initialized) return
        val entry = LogEntry(
            timeMillis = System.currentTimeMillis(),
            pid = Process.myPid(),
            tid = Process.myTid(),
            level = LogLevel.fromPriority(priority),
            tag = tag ?: "App",
            message = message,
        )
        handler?.post {
            val written = if (detailed) entry else entry.copy(message = LogRedactor.redact(entry.message))
            append(written, format(written))
        }
    }

    /** logcat 镜像来的整行，格式相同，原样写入 */
    fun ingestLogcatLine(raw: String) {
        if (!initialized || raw.isEmpty()) return
        handler?.post {
            val line = if (detailed) raw else LogRedactor.redact(raw)
            val entry = parseLine(line) ?: LogEntry(
                timeMillis = System.currentTimeMillis(),
                pid = 0, tid = 0, level = LogLevel.I, tag = "logcat", message = line,
            )
            append(entry, line)
        }
    }

    // 在 handler 线程执行
    private fun append(entry: LogEntry, line: String) {
        synchronized(ring) {
            ring.addLast(entry)
            while (ring.size > RING_CAPACITY) ring.removeFirst()
        }
        _version.value = _version.value + 1

        val w = writer ?: return
        runCatching {
            w.write(line)
            w.newLine()
            currentBytes += line.toByteArray(Charsets.UTF_8).size + 1
            if (currentBytes >= MAX_FILE_BYTES && SystemClock.uptimeMillis() >= rotateRetryAt) rotate()
        }
        handler?.removeCallbacks(flushRunnable)
        handler?.postDelayed(flushRunnable, FLUSH_DELAY_MS)
    }

    // ---- 查看、导出与清空 ----

    /** 内存里的日志，旧的在前 */
    fun snapshot(): List<LogEntry> = synchronized(ring) { ArrayList(ring) }

    /** 日志文件的总大小 */
    fun diskSizeBytes(): Long =
        if (initialized) logFilesOldestFirst().sumOf { it.length() } else 0L

    /** 把全部日志导出成可分享的临时文件，没开详细日志时逐行脱敏。在 IO 线程调用 */
    fun exportShareUri(): Uri? {
        if (!initialized) return null
        flushBlocking()
        val redact = !detailed
        return runCatching {
            val shareDir = File(appContext.cacheDir, "share").apply { mkdirs() }
            // 删除一天前导出的文件
            val cutoff = System.currentTimeMillis() - EXPORT_TTL_MS
            shareDir.listFiles { f -> f.name.startsWith(EXPORT_PREFIX) && f.lastModified() < cutoff }?.forEach { it.delete() }
            val dest = File.createTempFile("$EXPORT_PREFIX${exportStamp()}-", ".txt", shareDir)
            dest.bufferedWriter().use { writeExport(it, redact) }
            FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", dest)
        }.onFailure { log(Log.WARN, "AppLog", "日志导出失败\n${it.stackTraceToString()}") }.getOrNull()
    }

    /** 导出到「下载/QAlbum」（Android 10 起），返回文件名，失败时为 null。有的应用收到分享后读不到，从下载里发最稳妥 */
    fun exportToDownloads(): String? {
        if (!initialized || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        flushBlocking()
        val redact = !detailed
        val resolver = appContext.contentResolver
        val name = "$EXPORT_PREFIX${exportStamp()}.txt"
        var uri: Uri? = null
        return runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$DOWNLOADS_FOLDER")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("无法在下载目录建文件")
            uri = target
            (resolver.openOutputStream(target) ?: error("无法写入下载目录")).bufferedWriter().use { writeExport(it, redact) }
            resolver.update(target, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            name
        }.onFailure {
            uri?.let { runCatching { resolver.delete(it, null, null) } }
            log(Log.WARN, "AppLog", "日志保存到下载失败\n${it.stackTraceToString()}")
        }.getOrNull()
    }

    /** 设备信息加全部日志，旧的在前；[redact] 为真时逐行脱敏 */
    private fun writeExport(out: Writer, redact: Boolean) {
        out.write(exportHeader())
        logFilesOldestFirst().forEach { f ->
            runCatching { f.forEachLine { out.appendLine(if (redact) LogRedactor.redact(it) else it) } }
        }
    }

    private fun exportStamp(): String = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

    fun clear() {
        val h = handler
        if (h == null) {
            synchronized(ring) { ring.clear() }
            _version.value = _version.value + 1
            return
        }
        h.post {
            closeWriter()
            logFilesOldestFirst().forEach { it.delete() }
            currentBytes = 0
            rotateRetryAt = 0
            openWriter()
            synchronized(ring) { ring.clear() }
            _version.value = _version.value + 1
        }
    }

    /** 等待写入完成，崩溃前与导出前用 */
    fun flushBlocking(timeoutMs: Long = 2000) {
        val h = handler ?: return
        val latch = CountDownLatch(1)
        h.post {
            runCatching { writer?.flush() }
            latch.countDown()
        }
        runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    // ---- 文件与解析 ----

    private fun openWriter() {
        runCatching {
            val current = File(logDir, CURRENT_NAME)
            writer = BufferedWriter(FileWriter(current, /* append = */ true))
            currentBytes = current.length()
        }
    }

    /** 分开处理：刷盘失败时也要关闭，否则泄漏描述符 */
    private fun closeWriter() {
        val w = writer ?: return
        writer = null
        runCatching { w.flush() }
        runCatching { w.close() }
    }

    private fun rotate() {
        closeWriter()
        runCatching {
            // 删掉最旧的，其余依次后移
            File(logDir, "$CURRENT_NAME.$MAX_ROTATED_FILES").delete()
            for (i in MAX_ROTATED_FILES - 1 downTo 1) {
                val from = File(logDir, "$CURRENT_NAME.$i")
                if (from.exists()) from.renameTo(File(logDir, "$CURRENT_NAME.${i + 1}"))
            }
            File(logDir, CURRENT_NAME).renameTo(File(logDir, "$CURRENT_NAME.1"))
        }
        currentBytes = 0
        openWriter()
        // 仍然超限说明轮转没成功，过一会儿再试
        rotateRetryAt = if (currentBytes >= MAX_FILE_BYTES) {
            SystemClock.uptimeMillis() + ROTATE_RETRY_BACKOFF_MS
        } else 0
    }

    /** 全部日志文件，旧的在前 */
    private fun logFilesOldestFirst(): List<File> {
        val files = ArrayList<File>()
        for (i in MAX_ROTATED_FILES downTo 1) {
            val f = File(logDir, "$CURRENT_NAME.$i")
            if (f.exists()) files.add(f)
        }
        val current = File(logDir, CURRENT_NAME)
        if (current.exists()) files.add(current)
        return files
    }

    private fun seedRingFromDisk() {
        val tail = readTail(File(logDir, CURRENT_NAME), SEED_TAIL_BYTES)
        if (tail.isEmpty()) return
        // 上次可能开着详细日志，读回前脱敏
        val text = if (detailed) tail else LogRedactor.redact(tail)
        val parsed = ArrayList<LogEntry>()
        for (line in text.split('\n')) {
            if (line.isEmpty()) continue
            val e = parseLine(line)
            if (e != null) {
                parsed.add(e)
            } else if (parsed.isNotEmpty()) {
                // 没有行首的是上一条的续行，如堆栈
                val last = parsed.removeAt(parsed.lastIndex)
                parsed.add(last.copy(message = last.message + "\n" + line))
            } else {
                parsed.add(LogEntry(System.currentTimeMillis(), 0, 0, LogLevel.I, "logcat", line))
            }
        }
        synchronized(ring) {
            val start = (parsed.size - RING_CAPACITY).coerceAtLeast(0)
            for (i in start until parsed.size) ring.addLast(parsed[i])
        }
        _version.value = _version.value + 1
    }

    private fun readTail(file: File, maxBytes: Long): String {
        if (!file.exists()) return ""
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val len = raf.length()
                val start = (len - maxBytes).coerceAtLeast(0)
                raf.seek(start)
                val bytes = ByteArray((len - start).toInt())
                raf.readFully(bytes)
                var text = String(bytes, Charsets.UTF_8)
                if (start > 0) {
                    val nl = text.indexOf('\n')
                    if (nl >= 0) text = text.substring(nl + 1)
                }
                text
            }
        }.getOrDefault("")
    }

    private fun parseLine(line: String): LogEntry? {
        val m = LINE_REGEX.matchEntire(line) ?: return null
        val (date, pid, tid, lvl, rest) = m.destructured
        val sep = rest.indexOf(": ").let { if (it >= 0) it else rest.indexOf(':') }
        val tag = if (sep >= 0) rest.substring(0, sep) else rest
        val msg = if (sep >= 0) rest.substring(sep + (if (rest.getOrNull(sep + 1) == ' ') 2 else 1)) else ""
        val millis = runCatching {
            PARSE_FORMAT.get()!!.parse("${currentYear()} $date")!!.time
        }.getOrDefault(System.currentTimeMillis())
        return LogEntry(
            timeMillis = millis,
            pid = pid.toIntOrNull() ?: 0,
            tid = tid.toIntOrNull() ?: 0,
            level = LogLevel.fromChar(lvl[0]),
            tag = tag,
            message = msg,
        )
    }

    private fun currentYear(): Int =
        Calendar.getInstance().get(Calendar.YEAR)

    private fun exportHeader(): String = buildString {
        val pkg = appContext.packageName
        val pInfo = runCatching { appContext.packageManager.getPackageInfo(pkg, 0) }.getOrNull()
        appendLine("==== QAlbum 日志导出 ====")
        appendLine("导出时间: ${FULL_TIME_FORMAT.get()!!.format(Date())}")
        appendLine("应用版本: ${pInfo?.versionName ?: "?"} (build ${pInfo?.longVersionCodeCompat ?: 0})")
        appendLine("包名: $pkg")
        appendLine("设备: ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("系统: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("=========================")
        appendLine()
    }

    private val PackageInfo.longVersionCodeCompat: Long
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) longVersionCode else @Suppress("DEPRECATION") versionCode.toLong()

    /** 格式化成一行 */
    fun format(entry: LogEntry): String =
        "${TIME_FORMAT.get()!!.format(Date(entry.timeMillis))} ${entry.pid} ${entry.tid} " +
            "${entry.level.char} ${entry.tag}: ${entry.message}"

    fun formatTime(millis: Long): String = TIME_FORMAT.get()!!.format(Date(millis))
}
