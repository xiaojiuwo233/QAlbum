package com.xjw.qalbum.ui.imageloading

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.media.ExifInterface
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import coil3.ImageLoader
import com.xjw.qalbum.service.demo.DemoMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.Closeable
import java.io.File

/** 一张图的分块来源，用完 [close] */
interface ImageTileSource : Closeable {
    /** 没有按方向转正的宽高 */
    val rawSize: IntSize

    /** EXIF 方向，分块要与整图一致 */
    val exifOrientation: Int

    /** 解出转正后的 [rect]，每 [sample] 个像素取一个；已关闭或失败时为 null */
    fun decode(rect: IntRect, sample: Int, orientation: Int): Bitmap?
}

/** 从文件分块解码，同一个解码器不能并发使用 */
private class RegionTileSource(
    private val decoder: BitmapRegionDecoder,
    private val file: ParcelFileDescriptor,
    override val rawSize: IntSize,
    override val exifOrientation: Int,
) : ImageTileSource {
    private val lock = Any()
    private var closed = false

    override fun decode(rect: IntRect, sample: Int, orientation: Int): Bitmap? {
        val raw = TileMath.toRaw(rect, orientation, rawSize.width, rawSize.height)
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = synchronized(lock) {
            if (closed) return null
            runCatching { decoder.decodeRegion(Rect(raw.left, raw.top, raw.right, raw.bottom), options) }.getOrNull()
        } ?: return null
        val matrix = orientationMatrix(orientation) ?: return bitmap
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, false).also { if (it !== bitmap) bitmap.recycle() }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            decoder.recycle()
        }
        runCatching { file.close() }
    }

    private companion object {
        /** 把原始像素转正的变换，与 [TileMath.toRaw] 对应 */
        fun orientationMatrix(orientation: Int): Matrix? = when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> Matrix().apply { setScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_180 -> Matrix().apply { setRotate(180f) }
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> Matrix().apply { setRotate(180f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSPOSE -> Matrix().apply { setRotate(90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> Matrix().apply { setRotate(90f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> Matrix().apply { setRotate(-90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> Matrix().apply { setRotate(-90f) }
            else -> null
        }
    }
}

/** 打开分块解码器，动图与不支持的格式为 null */
class ImageTileSources internal constructor(
    private val imageLoader: ImageLoader,
    private val fastPath: FdFastPath,
    private val demo: DemoMode,
) {
    suspend fun open(model: Any?): ImageTileSource? = withContext(Dispatchers.IO) {
        if (demo.current()) return@withContext demoSource(model)
        try {
            val file = when (model) {
                is ImageEntityModel -> {
                    val entity = model.entity
                    if (entity.isAnimated || entity.mime == "image/gif") return@withContext null
                    fastPath.openRead(entity.path) ?: cachedCopy(entityDiskKey(entity))
                }
                is FileAccessPath -> File(model.path).takeIf { it.canRead() }
                    ?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }
                    ?: fastPath.openRead(model.path)
                else -> null
            } ?: return@withContext null
            open(file)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.w(t, "分块解码打不开")
            null
        }
    }

    private fun demoSource(model: Any?): ImageTileSource? = when (model) {
        is ImageEntityModel -> model.entity.takeIf { it.width > 0 && it.height > 0 }
            ?.let { DemoTileSource(it.demoSeed, IntSize(it.width, it.height)) }
        is FileAccessPath -> model.takeIf { it.width > 0 && it.height > 0 }
            ?.let { DemoTileSource(it.seed, IntSize(it.width, it.height)) }
        else -> null
    }

    /** 打开后即使缓存被清掉也能继续读 */
    private fun cachedCopy(key: String): ParcelFileDescriptor? {
        val snapshot = imageLoader.diskCache?.openSnapshot(key) ?: return null
        return snapshot.use { ParcelFileDescriptor.open(it.data.toFile(), ParcelFileDescriptor.MODE_READ_ONLY) }
    }

    private fun open(file: ParcelFileDescriptor): ImageTileSource? {
        try {
            val fd = file.fileDescriptor
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFileDescriptor(fd, null, bounds)
            val mime = bounds.outMimeType
            if (mime !in REGION_MIMES) {
                file.close()
                return null
            }
            Os.lseek(fd, 0, OsConstants.SEEK_SET)
            // 只有这几种格式整图解码时会按 EXIF 转正，分块保持一致
            val orientation = if (mime in EXIF_MIMES) {
                runCatching { ExifInterface(fd).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
                    .getOrDefault(ExifInterface.ORIENTATION_NORMAL).also { Os.lseek(fd, 0, OsConstants.SEEK_SET) }
            } else {
                ExifInterface.ORIENTATION_NORMAL
            }
            @Suppress("DEPRECATION")
            val decoder = if (Build.VERSION.SDK_INT >= 31) BitmapRegionDecoder.newInstance(file) else BitmapRegionDecoder.newInstance(fd, false)
            if (decoder == null) {
                file.close()
                return null
            }
            return RegionTileSource(decoder, file, IntSize(decoder.width, decoder.height), orientation)
        } catch (t: Throwable) {
            runCatching { file.close() }
            throw t
        }
    }

    private companion object {
        val REGION_MIMES = setOf("image/jpeg", "image/png", "image/webp", "image/heic", "image/heif")
        val EXIF_MIMES = setOf("image/jpeg", "image/webp", "image/heic", "image/heif")
    }
}

/** 没有提供时只显示整图 */
val LocalImageTileSources = staticCompositionLocalOf<ImageTileSources?> { null }

/** 按原图尺寸画出示意图的一块 */
private class DemoTileSource(private val seed: Long, override val rawSize: IntSize) : ImageTileSource {
    override val exifOrientation: Int = ExifInterface.ORIENTATION_NORMAL

    override fun decode(rect: IntRect, sample: Int, orientation: Int): Bitmap =
        DemoImages.renderRegion(seed, rawSize.width, rawSize.height, rect, sample)

    override fun close() = Unit
}
