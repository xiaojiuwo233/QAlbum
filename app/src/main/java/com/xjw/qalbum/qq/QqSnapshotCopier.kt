package com.xjw.qalbum.qq

import android.os.Build
import android.system.ErrnoException
import android.system.Int64Ref
import android.system.Os
import com.xjw.qalbum.fileops.QqReadAccess
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/** QQ 正在写数据库，没能复制到一致的副本 */
internal class QqDatabaseBusyException : IllegalStateException("QQ 正在写入数据库")

/**
 * 把 QQ 数据库（主库与 WAL）复制成私有副本，QQ 运行时也要保证一致。
 *
 * 先暂停 QQ 的 checkpoint（[Source.pin]），再依次复制主库与 WAL；复制后 WAL 文件头没变，并满足任一条件即为一致：
 * 1. WAL 从复制主库之前到复制完一直没有重新开始：期间写进主库的页都还在 WAL 里，以 WAL 为准；
 * 2. 主库从头到尾没有变过。
 *
 * 消息库不重试，每次要复制几个 GB；确定不可能一致时立即停下，抛 [QqDatabaseBusyException]。
 * 名称库很小，先复制，被占用时再试一次
 */
internal class QqSnapshotCopier(
    private val source: Source,
    private val directory: File,
    private val onProgress: (done: Long, total: Long) -> Unit,
    /** 每复制这么多核对一次 */
    private val checkEveryBytes: Long = CHECK_EVERY_BYTES,
) {
    /** [signature] 不同即内容可能变了 */
    data class FileState(val size: Long, val signature: String)

    interface Source {
        /** 三个数据库及其 WAL 的状态，不含不存在的文件 */
        suspend fun states(): Map<String, FileState>
        suspend fun open(name: String): InputStream

        /** 返回句柄或 [QqReadAccess] 的 PIN_ 常量 */
        suspend fun pin(name: String): Int
        suspend fun unpin(handle: Int)
    }

    /** [freeSpace] 是副本目录的剩余空间 */
    suspend fun copyAll(freeSpace: Long): Map<String, QqCopiedDatabase> {
        val states = source.states()
        val names = DATABASES.filter { it in states }
        check(MESSAGES in names) { "QQ 消息数据库不存在" }
        val sizes = names.associateWith { states.getValue(it).size + (states["$it-wal"]?.size ?: 0) }
        val total = sizes.values.sum()
        check(total > 0 && freeSpace > total + 32L * 1024 * 1024) { "空间不足，无法创建 QQ 只读副本" }
        var base = 0L
        val copies = LinkedHashMap<String, QqCopiedDatabase>()
        for (name in names.sortedBy { it == MESSAGES }) {
            val progress = { done: Long -> onProgress((base + done).coerceAtMost(total), total) }
            copies[name] = try {
                copyDatabase(name, progress)
            } catch (e: QqDatabaseBusyException) {
                if (name == MESSAGES) throw e
                delay(NAMES_RETRY_MS)
                copyDatabase(name, progress)
            }
            base += sizes.getValue(name)
        }
        return copies
    }

    private suspend fun copyDatabase(name: String, progress: (Long) -> Unit): QqCopiedDatabase {
        val wal = "$name-wal"
        val started = System.currentTimeMillis()
        val handle = source.pin(name)
        val pinMs = System.currentTimeMillis() - started
        fun busy(reason: String): Nothing {
            Timber.i("QQ snapshot busy: database=%s reason=%s pin=%d pinMs=%d ms=%d",
                name, reason, handle, pinMs, System.currentTimeMillis() - started)
            throw QqDatabaseBusyException()
        }
        try {
            // QQ 正在 checkpoint，这时复制多半不一致
            if (handle == QqReadAccess.PIN_BUSY) busy("pin")
            val before = source.states()
            val main = before[name] ?: busy("main_missing")
            val hasWal = wal in before
            // 要在复制主库之前读
            val walBefore = if (hasWal) walHeader(wal) else ByteArray(0)
            suspend fun walKept() = isWalHeader(walBefore) && walBefore.contentEquals(walHeader(wal))
            suspend fun mainKept() = source.states()[name] == main
            // 两个条件都已不可能满足
            val header = copyMain(name, main.size, progress) { if (!mainKept() && !walKept()) busy("changed_during_copy") }
                ?: busy("main_shrunk")
            val walCopy = File(directory, wal)
            if (hasWal) {
                val walSize = source.states()[wal]?.size ?: busy("wal_missing")
                if (copyWal(wal, walSize) { progress(main.size + it) } != walSize) busy("wal_incomplete")
            } else {
                walCopy.delete()
            }
            // 复制途中 WAL 重新开始了
            val walCopied = if (walCopy.length() >= WAL_HEADER_BYTES) walCopy.inputStream().use(::readHeader) else ByteArray(0)
            if (walCopied.isNotEmpty() && !walCopied.contentEquals(walHeader(wal))) busy("wal_restarted")
            val walKept = isWalHeader(walBefore) && walBefore.contentEquals(walCopied)
            val mainKept = mainKept()
            if (!walKept && !mainKept) busy("changed")
            Timber.i("QQ snapshot copied: database=%s pin=%d pinMs=%d bytes=%d wal=%d walKept=%s mainKept=%s ms=%d",
                name, handle, pinMs, main.size, walCopy.length(), walKept, mainKept, System.currentTimeMillis() - started)
            return QqCopiedDatabase(File(directory, name), header, qqRunning = handle != QqReadAccess.PIN_NOT_NEEDED)
        } finally {
            if (handle > 0) runCatching { source.unpin(handle) }
        }
    }

    /** 复制主库，去掉 QQ 加的 1024 字节文件头；文件变短时为 null。每 [checkEveryBytes] 调用一次 [verify] */
    private suspend fun copyMain(name: String, size: Long, progress: (Long) -> Unit, verify: suspend () -> Unit): QqCipherHeader? =
        source.open(name).use { input ->
            val header = ByteArray(QqCipherHeader.SIZE)
            input.readExactly(header)
            val decoded = QqCipherHeader.decode(header)
            val remaining = size - QqCipherHeader.SIZE
            check(remaining >= 0) { "QQ 数据库文件不完整" }
            var verified = 0L
            val copied = FileOutputStream(File(directory, name)).use { output ->
                copyRange(input, QqCipherHeader.SIZE.toLong(), remaining, output) { done ->
                    progress(QqCipherHeader.SIZE + done)
                    if (done - verified >= checkEveryBytes) {
                        verified = done
                        verify()
                    }
                }
            }
            if (copied == remaining) decoded else null
        }

    /** 复制 WAL 的前 [size] 字节，返回实际复制的字节数，被删除或截断时会更少 */
    private suspend fun copyWal(name: String, size: Long, progress: (Long) -> Unit): Long = try {
        source.open(name).use { input ->
            FileOutputStream(File(directory, name)).use { output -> copyRange(input, 0, size, output) { progress(it) } }
        }
    } catch (_: IOException) {
        -1
    } catch (_: IllegalStateException) {
        -1
    }

    /** 从 [start] 起复制 [count] 字节，返回实际复制的字节数。Android 9 起用 sendfile，几个 GB 少一半拷贝 */
    private suspend fun copyRange(
        input: InputStream,
        start: Long,
        count: Long,
        output: FileOutputStream,
        onCopied: suspend (Long) -> Unit,
    ): Long {
        var done = 0L
        if (input is FileInputStream && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val offset = Int64Ref(start)
            while (done < count) {
                currentCoroutineContext().ensureActive()
                val n = try {
                    Os.sendfile(output.fd, input.fd, offset, minOf(count - done, SENDFILE_CHUNK_BYTES))
                } catch (e: ErrnoException) {
                    // 一开始就不支持时改用读写，中途出错按读取失败处理
                    if (done > 0) throw IOException(e)
                    Timber.i("QQ snapshot sendfile unavailable: errno=%d", e.errno)
                    break
                }
                if (n <= 0) return done
                done += n
                onCopied(done)
            }
            if (done == count) return done
        }
        val buffer = ByteArray(BUFFER_BYTES)
        while (done < count) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buffer, 0, minOf(count - done, buffer.size.toLong()).toInt())
            if (n <= 0) break
            output.write(buffer, 0, n)
            done += n
            onCopied(done)
        }
        return done
    }

    /** 读不到时为空 */
    private suspend fun walHeader(name: String): ByteArray = try {
        source.open(name).use(::readHeader)
    } catch (_: IOException) {
        ByteArray(0)
    } catch (_: IllegalStateException) {
        ByteArray(0)
    }

    /** 只比较复制前后是否同一个头 */
    private fun isWalHeader(header: ByteArray): Boolean = header.size >= WAL_HEADER_BYTES

    private fun readHeader(input: InputStream): ByteArray {
        val header = ByteArray(WAL_HEADER_BYTES)
        var read = 0
        while (read < header.size) {
            val n = input.read(header, read, header.size - read)
            if (n < 0) break
            read += n
        }
        return header.copyOf(read)
    }

    companion object {
        const val MESSAGES = "nt_msg.db"
        val DATABASES = listOf(MESSAGES, "group_info.db", "profile_info.db")

        /** WAL 重新开始时，文件头里的 salt 与序号都会变 */
        const val WAL_HEADER_BYTES = 32
        private const val BUFFER_BYTES = 128 * 1024
        private const val NAMES_RETRY_MS = 500L

        /** 每段之间更新进度并响应取消 */
        private const val SENDFILE_CHUNK_BYTES = 8L * 1024 * 1024
        private const val CHECK_EVERY_BYTES = 256L * 1024 * 1024
    }
}

internal fun InputStream.readExactly(bytes: ByteArray) {
    var offset = 0
    while (offset < bytes.size) {
        val n = read(bytes, offset, bytes.size - offset)
        check(n > 0) { "QQ 数据库文件头不完整" }
        offset += n
    }
}
