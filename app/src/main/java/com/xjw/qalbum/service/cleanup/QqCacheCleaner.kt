package com.xjw.qalbum.service.cleanup

import android.os.DeadObjectException
import com.xjw.qalbum.access.AccessManager
import com.xjw.qalbum.analytics.Analytics
import com.xjw.qalbum.analytics.elapsedMs
import com.xjw.qalbum.analytics.qqCacheCleared
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.domain.model.AccessMode
import com.xjw.qalbum.fileops.BoundFileOps
import com.xjw.qalbum.fileops.FileOpsClient
import com.xjw.qalbum.fileops.FileOpsImpl
import com.xjw.qalbum.qq.QqCacheTargets
import com.xjw.qalbum.qq.QqStorageRoots
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * 「QQ 缓存」页：统计并清空 QQ 自己会清理的目录（见 [QqCacheTargets]）。内部目录只有 Root 进得去，
 * Shizuku 只能处理 Android/data
 */
class QqCacheCleaner(
    private val accessManager: AccessManager,
    private val fileOpsClient: FileOpsClient,
    private val settings: SettingsRepository,
    private val analytics: Analytics? = null,
) {
    enum class State { PRESENT, MISSING, DENIED, ERROR }

    data class Entry(val target: QqCacheTargets.Target, val path: String, val state: State, val files: Long, val bytes: Long) {
        val clearable: Boolean get() = state == State.PRESENT && files > 0
    }

    data class Child(val name: String, val directory: Boolean, val files: Long, val bytes: Long)

    /** [failed] 没删掉的项数，[refused] 不允许清空的路径数 */
    data class Report(val bytes: Long, val failed: Long, val refused: Int)

    /** 图片目录所在的 QQ */
    val roots: Flow<QqStorageRoots> = settings.chatpicPath.map(QqStorageRoots::fromChatpic).distinctUntilChanged()

    suspend fun mode(): AccessMode = accessManager.current().getAccessMode()

    /** 各目录的统计，文件访问没就绪时为 null */
    suspend fun scan(): List<Entry>? = withBound { bound ->
        val roots = roots.first()
        val targets = QqCacheTargets.all
        val paths = targets.map(roots::pathOf)
        val stats = paths.chunked(STAT_CHUNK).flatMap { chunk ->
            bound.callWithTimeout(TREE_TIMEOUT_MS) { it.pathStats(chunk.toTypedArray()) }.toList()
        }
        targets.mapIndexed { i, target -> Entry(target, paths[i], stateOf(stats[i * 3]), stats[i * 3 + 1], stats[i * 3 + 2]) }
    }

    /** [path] 里占用最大的几项 */
    suspend fun children(path: String, limit: Int = CHILD_LIMIT): List<Child> = withBound { bound ->
        bound.callWithTimeout(TREE_TIMEOUT_MS) { it.largestChildren(path, limit) }.mapNotNull(::parseChild)
    }.orEmpty()

    /** 逐个清空 [paths]，文件访问没就绪时为 null */
    suspend fun clear(paths: List<String>, onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): Report? = withBound { bound ->
        val started = System.nanoTime()
        var files = 0L
        var bytes = 0L
        var failed = 0L
        var refused = 0
        paths.forEachIndexed { index, path ->
            val result = bound.callWithTimeout(TREE_TIMEOUT_MS) { it.clearQqCache(arrayOf(path)) }
            if (result[0] < 0) {
                refused++
            } else {
                files += result[0]
                bytes += result[1]
                failed += result[2]
            }
            onProgress(index + 1, paths.size)
        }
        Timber.i("QQ cache cleared: dirs=%d files=%d bytes=%d failed=%d refused=%d", paths.size, files, bytes, failed, refused)
        analytics?.qqCacheCleared(paths.size, files, bytes, failed, refused, elapsedMs(started))
        Report(bytes, failed, refused)
    }

    /** 在特权进程执行 [block]，连接中断时重连一次再做一遍 */
    private suspend fun <T> withBound(block: suspend (BoundFileOps) -> T): T? = withContext(Dispatchers.IO) {
        repeat(2) { attempt ->
            val provider = accessManager.current()
            if (!provider.isAvailable()) return@withContext null
            val bound = fileOpsClient.bind(provider.getAccessMode()) ?: return@withContext null
            try {
                return@withContext block(bound)
            } catch (e: DeadObjectException) {
                if (attempt > 0) throw e
                Timber.w(e, "特权进程断开，重新连接")
            } finally {
                bound.close()
            }
        }
        null
    }

    companion object {
        /** 缓存目录可能有几万个文件，分开调用以免超时 */
        private const val STAT_CHUNK = 8
        private const val TREE_TIMEOUT_MS = 180_000L
        private const val CHILD_LIMIT = 8

        internal fun stateOf(code: Long): State = when (code) {
            FileOpsImpl.PATH_PRESENT -> State.PRESENT
            FileOpsImpl.PATH_MISSING -> State.MISSING
            FileOpsImpl.PATH_DENIED -> State.DENIED
            else -> State.ERROR
        }

        /** "D|文件数|字节数|名字" 或 "F|1|字节数|名字"，名字可能含 | */
        internal fun parseChild(line: String): Child? {
            val parts = line.split('|', limit = 4)
            if (parts.size < 4) return null
            return Child(
                name = parts[3],
                directory = parts[0] == "D",
                files = parts[1].toLongOrNull() ?: return null,
                bytes = parts[2].toLongOrNull() ?: return null,
            )
        }
    }
}
