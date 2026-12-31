package com.xjw.qalbum.access

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.content.ContextCompat
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.domain.model.AccessMode
import com.xjw.qalbum.fileops.DocumentFileOps
import com.xjw.qalbum.fileops.FileOpsBinder
import com.xjw.qalbum.fileops.HeaderBatchCodec
import com.xjw.qalbum.fileops.IFileOps
import com.xjw.qalbum.fileops.SafTree
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * 直接访问：用系统授予的权限读写图片目录，全部在应用进程里执行。
 * Android 10 及以下申请存储权限后按路径读写；Android 11 起由用户在系统的目录选择页授权。
 * 较新的系统不再允许选择 Android/data，升级前授权过的仍然有效
 */
class DirectFileAccess(
    private val context: Context,
    private val settings: SettingsRepository,
    /** 操作名与异常，供统计 */
    onFailure: (operation: String, error: Exception) -> Unit = { _, _ -> },
) : FileAccessProvider {

    private val tree = SafTree(context.contentResolver)

    /** 同一种失败只记一次，目录读不了时每个文件都会失败 */
    private val reported = ConcurrentHashMap.newKeySet<String>()

    internal val ops: IFileOps = if (BY_PATH) FileOpsBinder() else DocumentFileOps(tree) { operation, error ->
        if (reported.add("$operation ${error.javaClass.name}")) {
            Timber.w(error, "Direct access failed: %s", operation)
            onFailure(operation, error)
        }
    }

    private val probe = ReadProbe()

    override fun getAccessMode(): AccessMode = AccessMode.DIRECT

    override suspend fun isAvailable(): Boolean = isGranted(settings.chatpicPath.first())

    /** 有权读写 [path] 所在的目录；能不能真正读到见 [canReadPictures] */
    suspend fun isGranted(path: String): Boolean = withContext(Dispatchers.IO) {
        if (BY_PATH) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        } else {
            tree.refresh()
            tree.covers(path)
        }
    }

    /** 目录选择页打开的位置 */
    fun folderToRequest(path: String): Uri? = tree.folderToRequest(path)

    /** 保留用户选的目录；它不包含 [folderToRequest] 时返回 false */
    fun accept(folder: Uri, path: String): Boolean = tree.accept(folder, path)

    override suspend fun exists(path: String): Boolean = withContext(Dispatchers.IO) { ops.statFiles(arrayOf(path)).single().first() in "SO" }

    override suspend fun canReadPictures(root: String): Boolean = withContext(Dispatchers.IO) { probe.canRead(ops, root) }

    override suspend fun readFile(path: String): InputStream = withContext(Dispatchers.IO) {
        ParcelFileDescriptor.AutoCloseInputStream(ops.openRead(path) ?: throw AccessException("无法读取：$path"))
    }

    override suspend fun readHeader(path: String, n: Int): ByteArray? = readHeaders(listOf(path), n).single()

    override suspend fun readHeaders(paths: List<String>, n: Int): List<ByteArray?> = withContext(Dispatchers.IO) {
        HeaderBatchCodec.unpack(ops.readHeaders(paths.toTypedArray(), n), paths.size)
    }

    companion object {
        /** Android 10 及以下有存储权限就能按路径读写其他应用的 Android/data */
        val BY_PATH = Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q
    }
}
