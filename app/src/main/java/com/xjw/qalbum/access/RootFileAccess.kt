package com.xjw.qalbum.access

import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.io.SuFile
import com.topjohnwu.superuser.io.SuFileInputStream
import com.xjw.qalbum.domain.model.AccessMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.InputStream

/** Root 方式的文件访问（libsu）。扫描优先用 RootFileOpsService，只在绑定失败时用这里的命令 */
class RootFileAccess : FileAccessProvider {

    override fun getAccessMode(): AccessMode = AccessMode.ROOT

    override suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        try {
            // libsu 会一直沿用第一次建的 shell，当时没授权的话要关掉重建。
            // 关掉后第一次仍会取到这个已关的 shell，所以再取一次
            Shell.getCachedShell()?.takeIf { !it.isRoot }?.let { stale ->
                stale.close()
                Shell.getCachedShell()
            }
            // 第一次调用会请求 Root，要等结果
            Shell.getShell().isRoot
        } catch (t: Throwable) {
            Timber.w(t, "RootFileAccess isAvailable() failed")
            false
        }
    }

    override suspend fun exists(path: String): Boolean = withContext(Dispatchers.IO) {
        SuFile(path).exists()
    }

    /** Root 不受里面目录的权限限制 */
    override suspend fun canReadPictures(root: String): Boolean = withContext(Dispatchers.IO) {
        val q = root.shellSingleQuote()
        Shell.cmd("test -d $q && test -r $q && test -x $q").exec().isSuccess
    }

    override suspend fun readFile(path: String): InputStream = withContext(Dispatchers.IO) {
        SuFileInputStream.open(SuFile(path))
    }

    override suspend fun readHeader(path: String, n: Int): ByteArray? = withContext(Dispatchers.IO) {
        try {
            SuFileInputStream.open(SuFile(path)).use { stream ->
                val buf = ByteArray(n)
                var total = 0
                while (total < n) {
                    val r = stream.read(buf, total, n - total)
                    if (r == -1) break
                    total += r
                }
                if (total == 0) null else buf.copyOf(total)
            }
        } catch (t: Throwable) {
            Timber.w(t, "Root readHeader failed: $path")
            null
        }
    }

    override suspend fun readHeaders(paths: List<String>, n: Int): List<ByteArray?> =
        withContext(Dispatchers.IO) {
            if (paths.isEmpty()) return@withContext emptyList()
            val result = ArrayList<ByteArray?>(paths.size)
            for (chunk in paths.chunked(SHELL_HEADER_CHUNK)) {
                // 一批文件一条命令
                val parsed = parseBatchHeaderOutput(runScriptOut(buildBatchReadHeaderScript(chunk, n)), chunk.size)
                if (parsed != null) {
                    result.addAll(parsed)
                } else {
                    // 输出不完整时逐个读取
                    for (p in chunk) result.add(readHeader(p, n))
                }
            }
            result
        }

    /** 返回标准输出，失败时为空 */
    private fun runScriptOut(script: String): String =
        runCatching { Shell.cmd(script).exec().out.joinToString("\n") }.getOrDefault("")
}
