package com.xjw.qalbum.access

import android.content.pm.PackageManager
import android.os.RemoteException
import com.xjw.qalbum.domain.model.AccessMode
import com.xjw.qalbum.fileops.BoundFileOps
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import timber.log.Timber
import java.io.IOException
import java.io.InputStream

/** Shizuku 方式的文件访问，用 shell 命令读取。扫描优先用 FileOpsUserService，只在绑定失败时用这里的命令 */
class ShizukuFileAccess(
    /** 连接 FileOpsUserService，连不上时为 null */
    private val bind: suspend () -> BoundFileOps?,
) : FileAccessProvider {

    private val probe = ReadProbe()

    override fun getAccessMode(): AccessMode = AccessMode.SHIZUKU

    override suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        try {
            // 服务在运行，且已授权
            Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (t: Throwable) {
            Timber.w(t, "Shizuku isAvailable() failed")
            false
        }
    }

    /** 上级目录不让进时看不出有没有，按存在处理，由 [canReadPictures] 判断没有权限 */
    override suspend fun exists(path: String): Boolean {
        if (!isAvailable()) return false
        return runShell("ls -d '${path.escape()}' 2>&1").let { it.isNotBlank() && "No such file" !in it }
    }

    /** 与扫描一样经服务读取；连不上时只能看外层目录的权限 */
    override suspend fun canReadPictures(root: String): Boolean {
        if (!isAvailable()) return false
        bind()?.let { bound ->
            try {
                return bound.callWithTimeout { probe.canRead(it, root) }
            } catch (e: RemoteException) {
                Timber.w(e, "Shizuku read probe failed")
            } finally {
                bound.close()
            }
        }
        val q = "'${root.escape()}'"
        return runShellExit("test -d $q && test -r $q && test -x $q") == 0
    }

    override suspend fun readFile(path: String): InputStream = withContext(Dispatchers.IO) {
        if (!isAvailable()) throw AccessException("Shizuku 不可用")
        val process = invokeNewProcess(arrayOf("sh", "-c", "cat '${path.escape()}' 2>/dev/null"))
            ?: throw AccessException("Shizuku newProcess 失败: $path")
        ProcessInputStream(process)
    }

    override suspend fun readHeader(path: String, n: Int): ByteArray? {
        if (!isAvailable()) return null
        return execShell("head -c $n '${path.escape()}'") { process ->
            val bytes = process.inputStream.use { it.readBytes() }
            process.waitFor()
            bytes
        }?.takeIf { it.isNotEmpty() }
    }

    override suspend fun readHeaders(paths: List<String>, n: Int): List<ByteArray?> {
        if (paths.isEmpty()) return emptyList()
        if (!isAvailable()) return List(paths.size) { null }
        val result = ArrayList<ByteArray?>(paths.size)
        for (chunk in paths.chunked(SHELL_HEADER_CHUNK)) {
            // 一批文件一条命令
            val parsed = parseBatchHeaderOutput(runShell(buildBatchReadHeaderScript(chunk, n)), chunk.size)
            if (parsed != null) {
                result.addAll(parsed)
            } else {
                // 输出不完整时逐个读取
                for (p in chunk) result.add(readHeader(p, n))
            }
        }
        return result
    }

    /**
     * 在 shell 子进程里执行 [cmd] 并用 [consume] 读取输出，失败时为 null。
     * 丢弃 stderr，写满会卡住；取消时关掉子进程，否则读取不会停
     */
    private suspend fun <T : Any> execShell(cmd: String, consume: (Process) -> T): T? =
        withContext(Dispatchers.IO) {
            val process = invokeNewProcess(arrayOf("sh", "-c", "exec 2>/dev/null\n$cmd"))
                ?: return@withContext null
            try {
                coroutineScope {
                    // 先等在取消信号上再开始读，确保取消能生效
                    val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            runCatching { process.destroy() }
                        }
                    }
                    try {
                        consume(process)
                    } finally {
                        watcher.cancel()
                    }
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Timber.w(t, "Shizuku shell exec failed: $cmd")
                null
            } finally {
                runCatching { process.destroy() }
            }
        }

    /** 返回标准输出，失败时为空 */
    private suspend fun runShell(cmd: String): String = execShell(cmd) { process ->
        val out = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor()
        out
    } ?: ""

    private suspend fun runShellExit(cmd: String): Int = execShell(cmd) { process ->
        process.inputStream.use { input ->
            // 读掉输出，否则写满管道会卡住
            val buf = ByteArray(1024)
            while (input.read(buf) != -1) continue
        }
        process.waitFor()
    } ?: -1

    private fun invokeNewProcess(cmd: Array<String>): Process? = ShizukuShell.newProcess(cmd)

    private fun String.escape(): String = replace("'", "'\\''")

    /** 读到末尾时核对退出码，不为 0 就抛异常，免得把中断的内容当成完整文件；关闭时一并结束子进程 */
    private class ProcessInputStream(private val process: Process) : InputStream() {
        private val delegate = process.inputStream
        private var exitChecked = false

        override fun read(): Int = checkOnEof(delegate.read())
        override fun read(b: ByteArray, off: Int, len: Int): Int = checkOnEof(delegate.read(b, off, len))
        override fun available(): Int = delegate.available()

        private fun checkOnEof(r: Int): Int {
            if (r == -1 && !exitChecked) {
                exitChecked = true
                val exit = try {
                    process.waitFor()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("等待 cat 子进程退出被中断", e)
                }
                if (exit != 0) {
                    throw IOException("cat 子进程异常退出（exit=$exit），内容可能为空或截断")
                }
            }
            return r
        }

        override fun close() {
            try {
                delegate.close()
            } finally {
                try {
                    process.destroy()
                } catch (_: Throwable) {
                }
            }
        }
    }
}
