package com.xjw.qalbum.access

import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.io.SuFile
import com.topjohnwu.superuser.io.SuFileInputStream
import com.xjw.qalbum.domain.model.AccessMode
import com.xjw.qalbum.domain.model.FileInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.InputStream

/**
 * Root 模式文件访问实现（基于 libsu）
 *
 * Root 模式比 Shizuku 多了访问 QQ 私有目录的能力（QQNT 数据库）。
 * **扫描管线不走这里**——它优先使用 AIDL RootService（com.xjw.qalbum.fileops，
 * 原生 IO），仅在绑定失败时降级 shell 流式命令。
 */
class RootFileAccess : FileAccessProvider {

    override fun getAccessMode(): AccessMode = AccessMode.ROOT

    override suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        try {
            // libsu 会一直用第一次建的 shell：那时还没授权的话缓存的是普通 shell，
            // 用户之后在 Root 管理器里允许了也拿不到 root，所以先关掉它，下面重新建（会再请求一次 root）。
            // 关掉后第一次取缓存还会拿到这个已关的 shell（同时清掉缓存），所以再取一次
            Shell.getCachedShell()?.takeIf { !it.isRoot }?.let { stale ->
                stale.close()
                Shell.getCachedShell()
            }
            // libsu 在第一次调用时会异步请求 root，需要主动等待结果
            Shell.getShell().isRoot
        } catch (t: Throwable) {
            Timber.w(t, "RootFileAccess isAvailable() failed")
            false
        }
    }

    override suspend fun exists(path: String): Boolean = withContext(Dispatchers.IO) {
        SuFile(path).exists()
    }

    override suspend fun canReadDir(dir: String): Boolean = withContext(Dispatchers.IO) {
        val q = dir.shellSingleQuote()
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
                // 整批一条命令走 libsu 常驻 shell：脚本内逐项 head|base64 带定界输出，
                // 避免每文件一次 SuFileInputStream 开流往返
                val parsed = parseBatchHeaderOutput(runScriptOut(buildBatchReadHeaderScript(chunk, n)), chunk.size)
                if (parsed != null) {
                    result.addAll(parsed)
                } else {
                    // 定界段数不符（输出被截断/base64 不可用）：该批退回逐文件读，保证正确性
                    for (p in chunk) result.add(readHeader(p, n))
                }
            }
            result
        }

    override suspend fun getFileInfo(path: String): FileInfo? = withContext(Dispatchers.IO) {
        val f = SuFile(path)
        if (!f.exists()) return@withContext null
        FileInfo(
            path = f.absolutePath,
            name = f.name,
            size = f.length(),
            lastModified = f.lastModified(),
        )
    }

    override suspend fun deleteFile(path: String): Boolean = withContext(Dispatchers.IO) {
        SuFile(path).delete()
    }

    override suspend fun moveFileNoReplace(src: String, dst: String): Boolean = withContext(Dispatchers.IO) {
        val quotedSrc = src.shellSingleQuote()
        val quotedDst = dst.shellSingleQuote()
        val script = "[ ! -e $quotedDst ] || exit 1; " +
            "mv -n -- $quotedSrc $quotedDst 2>/dev/null; " +
            "[ ! -e $quotedSrc ] && [ -e $quotedDst ] || exit 1; " +
            // 跨应用目录时 mv 退化为复制，新文件属于 shell / root：改成与所在目录同属主，改不了就放开读写，否则 QQ 读不到
            "o=\$(stat -c %u:%g -- \"\$(dirname -- $quotedDst)\"); " +
            "[ \"\$(stat -c %u -- $quotedDst)\" = \"\${o%%:*}\" ] || chown \"\$o\" -- $quotedDst 2>/dev/null || chmod 666 -- $quotedDst 2>/dev/null; " +
            "exit 0"
        try {
            Shell.cmd(script).exec().isSuccess
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    /** 在 libsu 常驻 root shell 执行脚本，返回 stdout 各行拼接（失败返回空串） */
    private fun runScriptOut(script: String): String =
        runCatching { Shell.cmd(script).exec().out.joinToString("\n") }.getOrDefault("")
}
