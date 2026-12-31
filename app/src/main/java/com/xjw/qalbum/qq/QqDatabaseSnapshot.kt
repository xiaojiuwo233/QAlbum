package com.xjw.qalbum.qq

import android.content.Context
import android.os.ParcelFileDescriptor
import com.xjw.qalbum.fileops.BoundFileOps
import com.xjw.qalbum.fileops.FileOpsClient
import com.xjw.qalbum.fileops.QqReadAccess
import com.xjw.qalbum.domain.model.AccessMode
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.UUID

/** [userId] 是 QQ 所在的系统用户，应用分身一般是 999；[tail] 是 QQ 号的后四位，用来说明是哪个账号 */
internal data class QqAccount(val key: String, val uid: String, val userId: Int = 0, val tail: String = "")
/** [qqRunning]：复制时 QQ 在运行 */
internal data class QqCopiedDatabase(val file: File, val header: QqCipherHeader, val qqRunning: Boolean = false)
internal class QqDatabaseSnapshot(val directory: File, val databases: Map<String, QqCopiedDatabase>) : AutoCloseable {
    /** 复制时 QQ 在运行；副本读不出时，强制停止 QQ 再读多半可行 */
    val qqRunning: Boolean get() = databases.values.any { it.qqRunning }

    override fun close() {
        directory.deleteRecursively()
    }
}

internal class QqSnapshotReader(context: Context, private val client: FileOpsClient) {
    private val root = File(context.cacheDir, "qq-source-snapshots").apply {
        // 上次崩溃留下的副本
        if (exists()) deleteRecursively()
        mkdirs()
    }

    suspend fun bind(): BoundFileOps {
        // 先完成 Root 授权，不占用绑定服务的时间
        check(Shell.getShell().isRoot) { "未取得 QAlbum 的 Root 授权" }
        return client.bind(AccessMode.ROOT) ?: error("Root 已授权，但文件服务未能启动")
    }

    suspend fun accounts(bound: BoundFileOps, userId: Int): List<QqAccount> {
        val catalog = JSONArray(bound.callWithTimeout { it.qqAccountCatalog(userId) })
        return (0 until catalog.length()).map { index ->
            val account = catalog.getJSONObject(index)
            QqAccount(account.getString("account"), account.getString("uid"), userId, account.optString("tail"))
        }
    }

    /** 把这个账号的数据库复制成私有副本（见 [QqSnapshotCopier]），失败时删掉已复制的部分 */
    suspend fun snapshot(bound: BoundFileOps, account: QqAccount, onProgress: (Long, Long) -> Unit): QqDatabaseSnapshot {
        val directory = File(root, UUID.randomUUID().toString()).apply { check(mkdir()) }
        try {
            val source = object : QqSnapshotCopier.Source {
                override suspend fun states(): Map<String, QqSnapshotCopier.FileState> {
                    val json = JSONObject(bound.callWithTimeout { it.qqDatabaseState(account.userId, account.key) })
                    return buildMap {
                        json.keys().forEach { name ->
                            val state = json.getJSONObject(name)
                            put(name, QqSnapshotCopier.FileState(state.getLong("size"), signature = state.toString()))
                        }
                    }
                }

                override suspend fun open(name: String): InputStream = ParcelFileDescriptor.AutoCloseInputStream(
                    bound.callWithTimeout(onAbandoned = { it.close() }) { it.openQqDatabaseRead(account.userId, account.key, name) },
                )

                override suspend fun pin(name: String): Int = try {
                    bound.callWithTimeout { it.pinQqDatabase(account.userId, account.key, name) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 加不上锁也照样复制，由状态核对
                    QqReadAccess.PIN_FAILED
                }

                override suspend fun unpin(handle: Int) {
                    bound.callWithTimeout { it.unpinQqDatabase(handle) }
                }
            }
            val copies = QqSnapshotCopier(source, directory, onProgress).copyAll(root.usableSpace)
            return QqDatabaseSnapshot(directory, copies)
        } catch (t: Throwable) {
            directory.deleteRecursively()
            throw t
        }
    }

    /** 已停止或本就没在运行时返回 true */
    suspend fun forceStopQq(bound: BoundFileOps, userId: Int): Boolean = bound.callWithTimeout { it.forceStopQq(userId) } >= 0
}
