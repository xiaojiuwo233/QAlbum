package com.xjw.qalbum.qq

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.Process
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

internal data class QqAccount(val key: String, val uid: String)
/** [qqRunning]：复制时 QQ 在运行 */
internal data class QqCopiedDatabase(val file: File, val header: QqCipherHeader, val qqRunning: Boolean = false)
internal class QqDatabaseSnapshot(val directory: File, val databases: Map<String, QqCopiedDatabase>) : AutoCloseable {
    /** 复制时 QQ 在运行；副本读不出时，强制停止 QQ 再读多半可行 */
    val qqRunning: Boolean get() = databases.values.any { it.qqRunning }

    override fun close() {
        directory.deleteRecursively()
    }
}

/** 判断文件是否变过的字段；fingerprint 只在 Android 8.0 上有 */
private val SIGNATURE_FIELDS = listOf("size", "inode", "device", "mtime", "fingerprint")

internal class QqSnapshotReader(context: Context, private val client: FileOpsClient) {
    private val root = File(context.cacheDir, "qq-source-snapshots").apply {
        // 上次崩溃留下的副本
        if (exists()) deleteRecursively()
        mkdirs()
    }
    private val userId = Process.myUid() / 100_000

    suspend fun bind(): BoundFileOps {
        // 先完成 Root 授权，不占用绑定服务的时间
        check(Shell.getShell().isRoot) { "未取得 QAlbum 的 Root 授权" }
        return client.bind(AccessMode.ROOT) ?: error("Root 已授权，但文件服务未能启动")
    }

    suspend fun accounts(bound: BoundFileOps): List<QqAccount> {
        val catalog = JSONArray(bound.callWithTimeout { it.qqAccountCatalog(userId) })
        return (0 until catalog.length()).map { index ->
            val account = catalog.getJSONObject(index)
            QqAccount(account.getString("account"), account.getString("uid"))
        }
    }

    /** 把这个账号的数据库复制成私有副本（见 [QqSnapshotCopier]），失败时删掉已复制的部分 */
    suspend fun snapshot(bound: BoundFileOps, account: QqAccount, onProgress: (Long, Long) -> Unit): QqDatabaseSnapshot {
        val directory = File(root, UUID.randomUUID().toString()).apply { check(mkdir()) }
        try {
            val source = object : QqSnapshotCopier.Source {
                override suspend fun states(): Map<String, QqSnapshotCopier.FileState> {
                    val json = JSONObject(bound.callWithTimeout { it.qqDatabaseState(userId, account.key) })
                    return buildMap {
                        json.keys().forEach { name ->
                            if (name.endsWith("-shm") || json.isNull(name)) return@forEach
                            val state = json.getJSONObject(name)
                            // 不比较 ctime：只改属性时也会变，会误判成内容变了
                            val signature = SIGNATURE_FIELDS.joinToString("|") { state.opt(it)?.toString().orEmpty() }
                            put(name, QqSnapshotCopier.FileState(state.getLong("size"), signature))
                        }
                    }
                }

                override suspend fun open(name: String): InputStream = ParcelFileDescriptor.AutoCloseInputStream(
                    bound.callWithTimeout(onAbandoned = { it.close() }) { it.openQqDatabaseRead(userId, account.key, name) },
                )

                override suspend fun pin(name: String): Int = try {
                    bound.callWithTimeout { it.pinQqDatabase(userId, account.key, name) }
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
    suspend fun forceStopQq(bound: BoundFileOps): Boolean = bound.callWithTimeout { it.forceStopQq(userId) } >= 0
}
