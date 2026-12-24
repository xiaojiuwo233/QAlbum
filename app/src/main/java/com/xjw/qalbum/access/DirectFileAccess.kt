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

    /** 上次试读成功的文件 */
    @Volatile
    private var sample: String? = null

    override fun getAccessMode(): AccessMode = AccessMode.DIRECT

    override suspend fun isAvailable(): Boolean = isGranted(settings.chatpicPath.first())

    /** 有权读写 [path] 所在的目录；能不能真正读到见 [canReadDir] */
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

    /** 列得出内容，也打得开其中的文件。有的系统授权后仍读不到，只看授权会误判 */
    override suspend fun canReadDir(dir: String): Boolean = withContext(Dispatchers.IO) {
        sample?.takeIf { it.startsWith("$dir/") && opens(it) } != null || (tryRead(dir, SAMPLE_DEPTH) ?: true)
    }

    /** 往下找几个文件，有一个打得开就行；没有文件时为 null */
    private fun tryRead(dir: String, depth: Int): Boolean? {
        // 序号|名字|状态，读不了时名字为空
        val entries = ops.findFiles(arrayOf(dir), arrayOf("")).map { it.split('|', limit = 3) }
        if (entries.any { it[1].isEmpty() }) return false
        val files = entries.filter { it[2].startsWith("S|") }.take(SAMPLE_FILES)
        if (files.any { opens("$dir/${it[1]}") }) return true
        var result = if (files.isEmpty()) null else false
        if (depth > 0) for (folder in entries.filter { it[2] == "O" }.take(SAMPLE_FOLDERS)) {
            result = tryRead("$dir/${folder[1]}", depth - 1) ?: continue
            if (result) return true
        }
        return result
    }

    private fun opens(path: String): Boolean {
        val file = ops.openRead(path) ?: return false
        file.close()
        sample = path
        return true
    }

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

        /** 图片在 chatpic/来源/三字符/ 里 */
        private const val SAMPLE_DEPTH = 2
        private const val SAMPLE_FOLDERS = 8
        private const val SAMPLE_FILES = 3
    }
}
