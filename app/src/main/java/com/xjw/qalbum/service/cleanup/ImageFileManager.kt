package com.xjw.qalbum.service.cleanup

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.xjw.qalbum.access.AccessManager
import com.xjw.qalbum.analytics.Analytics
import com.xjw.qalbum.analytics.savedToAlbum
import com.xjw.qalbum.analytics.shared
import com.xjw.qalbum.data.db.dao.ImageDao
import com.xjw.qalbum.data.preferences.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException

/** 把图片导出到系统相册，或生成交给其他应用打开与分享的临时文件 */
class ImageFileManager(
    private val context: Context,
    private val accessManager: AccessManager,
    private val imageDao: ImageDao,
    private val analytics: Analytics? = null,
) {

    /** 临时文件目录。系统会在存储不足时清掉缓存目录，所以每次写之前都要确认它还在 */
    private fun tempDir(name: String): File = File(context.cacheDir, name).apply { mkdirs() }

    /** 清理与写入要排队，否则会把刚写好的文件当成旧文件删掉 */
    private val tempDirMutex = Mutex()

    /** Android 9 及以下导出到相册要有存储权限，没有时先请求 */
    fun canExportPreQ(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED

    /** 逐张导出，返回成功的 id；[from] 与 [thenTrash]（保存后移入回收站）只用于统计 */
    suspend fun exportAll(ids: Collection<Long>, subdir: String?, from: String, thenTrash: Boolean = false): List<Long> =
        ids.filter { exportToGallery(it, subdir) }.also { saved ->
            if (ids.isNotEmpty()) analytics?.savedToAlbum(from, "image", ids.size, saved.size, thenTrash)
        }

    /** 导出到 Pictures/QAlbum，或其下的子目录 [subdir] */
    suspend fun exportToGallery(imageId: Long, subdir: String? = null): Boolean = withContext(Dispatchers.IO) {
        val image = imageDao.getById(imageId) ?: return@withContext false
        val provider = accessManager.current()
        if (!provider.isAvailable()) return@withContext false

        var uri: Uri? = null
        try {
            val relativePath = buildString {
                append("Pictures/QAlbum")
                subdir?.let { SettingsRepository.sanitizeExportSubdir(it) }?.let { append("/").append(it) }
            }
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, image.filename)
                put(MediaStore.Images.Media.MIME_TYPE, image.mime.ifBlank { "image/jpeg" })
                // 缓存图没有 EXIF，不写拍摄时间就会全部排在导出当天
                put(MediaStore.Images.Media.DATE_TAKEN, image.mtime)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            uri = context.contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
            ) ?: return@withContext false

            context.contentResolver.openOutputStream(uri)?.use { out ->
                provider.readFile(image.path).use { input ->
                    input.copyTo(out)
                }
            } ?: throw IOException("openOutputStream returned null for $uri")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
            }
            Timber.i("ImageFileManager: exported $imageId to gallery")
            true
        } catch (t: Throwable) {
            // 失败时删掉已插入的条目，否则相册里会留下半截文件
            uri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
            Timber.e(t, "ImageFileManager.exportToGallery failed for $imageId")
            false
        }
    }

    /** 生成交给其他应用打开的临时文件 */
    suspend fun prepareExternalView(imageId: Long): ExternalViewTarget? = withContext(Dispatchers.IO) {
        val image = imageDao.getById(imageId) ?: return@withContext null
        val provider = accessManager.current()
        if (!provider.isAvailable()) return@withContext null

        try {
            tempDirMutex.withLock {
                val dir = tempDir(EXTERNAL_VIEW_DIR)
                val dest = File(dir, "${image.id}_${image.filename}")
                cleanStaleTempFiles(dir, keep = dest)
                provider.readFile(image.path).use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                }
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    dest,
                )
                ExternalViewTarget(uri = uri, mimeType = image.mime.ifBlank { "image/*" })
            }
        } catch (t: Throwable) {
            Timber.e(t, "ImageFileManager.prepareExternalView failed for $imageId")
            null
        }
    }.also { analytics?.shared(openWith = true, ok = it != null) }

    /** 生成分享用的临时文件。QQ 的缓存文件没有后缀，这里按格式补上 */
    suspend fun prepareShare(imageId: Long): ExternalViewTarget? = withContext(Dispatchers.IO) {
        val image = imageDao.getById(imageId) ?: return@withContext null
        val provider = accessManager.current()
        if (!provider.isAvailable()) return@withContext null
        try {
            tempDirMutex.withLock {
                val ext = extensionForMime(image.mime)
                val dir = tempDir(SHARE_DIR)
                val dest = File(dir, "qalbum_${image.id}.$ext")
                cleanStaleTempFiles(dir, keep = dest)
                provider.readFile(image.path).use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                }
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", dest)
                ExternalViewTarget(uri = uri, mimeType = image.mime.ifBlank { "image/*" })
            }
        } catch (t: Throwable) {
            Timber.e(t, "ImageFileManager.prepareShare failed for $imageId")
            null
        }
    }.also { analytics?.shared(openWith = false, ok = it != null) }

    /** 只清理超过 [TEMP_FILE_TTL_MS] 的旧文件，刚交出去的可能还在被读取 */
    private fun cleanStaleTempFiles(dir: File, keep: File) {
        val cutoff = System.currentTimeMillis() - TEMP_FILE_TTL_MS
        dir.listFiles()?.forEach { f ->
            if (f.absolutePath != keep.absolutePath && f.lastModified() < cutoff) {
                runCatching { f.delete() }
            }
        }
    }

    private fun extensionForMime(mime: String): String = when (mime.lowercase()) {
        "image/jpeg", "image/jpg" -> "jpg"
        "image/png" -> "png"
        "image/gif" -> "gif"
        "image/webp" -> "webp"
        "image/heic" -> "heic"
        "image/heif" -> "heif"
        "image/bmp" -> "bmp"
        else -> "jpg"
    }

    companion object {
        private const val TEMP_FILE_TTL_MS = 60 * 60 * 1000L

        /** 与 res/xml 里 FileProvider 的 cache-path 一致 */
        private const val EXTERNAL_VIEW_DIR = "external_view"
        private const val SHARE_DIR = "share"
    }
}

data class ExternalViewTarget(
    val uri: Uri,
    val mimeType: String,
)
