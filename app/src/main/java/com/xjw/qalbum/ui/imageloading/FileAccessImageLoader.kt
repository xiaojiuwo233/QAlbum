package com.xjw.qalbum.ui.imageloading

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.asImage
import coil3.decode.ContentMetadata
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.fetch.SourceFetchResult
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.key.Keyer
import coil3.memory.MemoryCache
import coil3.request.CachePolicy
import coil3.request.Options
import coil3.request.crossfade
import coil3.size.Dimension
import coil3.size.Size
import coil3.toUri
import com.xjw.qalbum.access.AccessManager
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.domain.model.AccessMode
import com.xjw.qalbum.fileops.BoundFileOps
import com.xjw.qalbum.qq.QqCachePaths
import com.xjw.qalbum.service.demo.DemoMode
import com.xjw.qalbum.service.video.VideoProbe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import okio.buffer
import okio.source
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 图片的读取入口。依次尝试特权进程的描述符（[FdFastPath]）、磁盘缓存、[FileAccessProvider]，最后一种读到后存进磁盘缓存。
 * [tile] 为真时优先读同一张图更小的版本，比读原图快得多；否则只在读不了时改读其他版本
 */
data class ImageEntityModel(val entity: ImageEntity, val tile: Boolean = false)

/** 直接按路径读取，如回收站里的文件；其余参数只给演示模式用 */
data class FileAccessPath(val path: String, val demoSeed: Long = 0, val width: Int = 0, val height: Int = 0)

/** 视频封面，取一帧存进磁盘缓存；[size] 或 [mtime] 变了就重新取 */
data class VideoFrameModel(val path: String, val size: Long, val mtime: Long, val width: Int = 0, val height: Int = 0)

/** 同一张图的各版本用同一个种子 */
internal val ImageEntity.demoSeed: Long get() = variantGroup ?: id

internal val FileAccessPath.seed: Long get() = demoSeed.takeIf { it != 0L } ?: path.hashCode().toLong()

/** 演示模式返回示意图，不读文件 */
private fun demoResult(seed: Long, width: Int, height: Int, options: Options): FetchResult {
    val (w, h) = DemoImages.pixelSize(width, height, options.size, options.scale)
    return ImageFetchResult(image = DemoImages.render(seed, w, h).asImage(), isSampled = true, dataSource = DataSource.DISK)
}

/** 示意图与真图分开缓存 */
private fun DemoMode.keySuffix(): String = if (isOn) "&demo" else ""

/**
 * 全应用共用的特权文件服务连接，每次读取只有一次跨进程调用。
 * 连接在独立的范围里建立：读取时不等待，滑动取消时也不会中断；失败或断开后隔一段时间再连
 */
internal class FdFastPath(
    private val accessManager: AccessManager,
    private val bind: suspend (AccessMode) -> BoundFileOps?,
) {
    private data class ActiveBinding(
        val mode: AccessMode,
        val handle: BoundFileOps,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bound = AtomicReference<ActiveBinding?>(null)
    private val binding = AtomicBoolean(false)

    @Volatile
    private var nextBindAt = 0L

    /** 不可用或打不开时为 null，由调用方换其他方式 */
    suspend fun openRead(path: String): ParcelFileDescriptor? {
        val snapshot = current() ?: return null
        return try {
            snapshot.handle.callWithTimeout(
                timeoutMs = OPEN_TIMEOUT_MS,
                onAbandoned = { pfd: ParcelFileDescriptor? -> pfd?.close() },
            ) { it.openRead(path) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            // 连接已断开，之后重新绑定
            if (bound.compareAndSet(snapshot, null)) {
                snapshot.handle.close()
                Timber.w(t, "图片 fd 快路径失活，降级 provider 读")
            }
            null
        }
    }

    /** 当前访问方式的连接。换过访问方式的丢掉，没有时在后台建立并返回 null */
    private suspend fun current(): ActiveBinding? {
        val mode = accessManager.current().getAccessMode()
        val active = bound.get()
        if (active?.mode == mode) return active
        if (active != null && bound.compareAndSet(active, null)) active.handle.close()
        maybeBindAsync(mode)
        return null
    }

    /** 应用启动时先连接，Shizuku 启动特权进程要两三秒。没授权时不执行 */
    suspend fun warmUp() {
        val access = accessManager.current()
        repeat(if (access.getAccessMode() == AccessMode.SHIZUKU) 10 else 1) {
            if (access.isAvailable()) return maybeBindAsync(access.getAccessMode())
            delay(300)
        }
    }

    /** 等待连接，最多 [timeoutMs]；视频取帧只能用描述符 */
    suspend fun awaitReady(timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            if (current() != null) return true
            if (SystemClock.elapsedRealtime() >= deadline) return false
            delay(100)
        }
    }

    private fun maybeBindAsync(mode: AccessMode) {
        if (SystemClock.elapsedRealtime() < nextBindAt) return
        if (!binding.compareAndSet(false, true)) return
        scope.launch {
            try {
                val fresh = bind(mode)
                if (fresh != null) {
                    val active = ActiveBinding(mode, fresh)
                    if (accessManager.current().getAccessMode() != mode) {
                        fresh.close()
                    } else if (bound.compareAndSet(null, active)) {
                        nextBindAt = 0L
                        Timber.i("图片 fd 快路径就绪（$mode）")
                    } else {
                        fresh.close()
                    }
                } else {
                    nextBindAt = SystemClock.elapsedRealtime() + BIND_BACKOFF_MS
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                nextBindAt = SystemClock.elapsedRealtime() + BIND_BACKOFF_MS
                Timber.w(t, "图片 fd 快路径绑定失败")
            } finally {
                binding.set(false)
            }
        }
    }

    companion object {
        /** 界面上不能等默认的 30 秒 */
        private const val OPEN_TIMEOUT_MS = 10_000L

        /** 失败后隔这么久再试 */
        private const val BIND_BACKOFF_MS = 10_000L
    }
}

/** 取消时也要拿到流并关闭，否则进程与管道会泄漏 */
private suspend fun acquireProviderStream(accessManager: AccessManager, path: String): InputStream {
    val stream = withContext(NonCancellable) { accessManager.current().readFile(path) }
    try {
        currentCoroutineContext().ensureActive()
    } catch (ce: CancellationException) {
        runCatching { stream.close() }
        throw ce
    }
    return stream
}

private fun streamResult(stream: InputStream, metadata: ImageSource.Metadata? = null): SourceFetchResult = SourceFetchResult(
    source = ImageSource(source = stream.source().buffer(), fileSystem = FileSystem.SYSTEM, metadata = metadata),
    mimeType = null,
    dataSource = DataSource.DISK,
)

/** 带上描述符，Android 10 起解码器直接读取，不必先复制 */
private fun fdResult(pfd: ParcelFileDescriptor): SourceFetchResult = streamResult(
    ParcelFileDescriptor.AutoCloseInputStream(pfd),
    ContentMetadata("content://fd".toUri(), AssetFileDescriptor(pfd, 0, AssetFileDescriptor.UNKNOWN_LENGTH)),
)

private fun cachedResult(cache: DiskCache, key: String, snapshot: DiskCache.Snapshot): SourceFetchResult = SourceFetchResult(
    source = ImageSource(file = snapshot.data, fileSystem = cache.fileSystem, diskCacheKey = key, closeable = snapshot),
    mimeType = null,
    dataSource = DataSource.DISK,
)

private class ImageEntityFetcher(
    private val data: ImageEntityModel,
    private val options: Options,
    private val accessManager: AccessManager,
    private val fastPath: FdFastPath,
    private val diskCache: DiskCache?,
    private val demo: DemoMode,
) : Fetcher {

    override suspend fun fetch(): FetchResult {
        val entity = data.entity
        if (demo.current()) return demoResult(entity.demoSeed, entity.width, entity.height, options)
        val smaller = if (data.tile) smallerVersions(entity, options.size) else emptyList()
        firstReadable(smaller + entity.path)?.let { return it }
        diskCache?.let { cachedByProvider(it, entity) }?.let { return it }
        // 扫描之后被 QQ 删掉或不再让读
        if (!data.tile) firstReadable(otherVersions(entity))?.let { return it }
        return streamResult(acquireProviderStream(accessManager, entity.path))
    }

    /** 这些版本不一定存在，QQ 留下的空文件也跳过 */
    private suspend fun firstReadable(paths: List<String>): FetchResult? {
        for (path in paths) {
            val file = fastPath.openRead(path) ?: continue
            if (file.statSize > 0) return fdResult(file)
            file.close()
        }
        return null
    }

    /** 读磁盘缓存，没有就读文件并存下；存不了时返回 null */
    private suspend fun cachedByProvider(cache: DiskCache, entity: ImageEntity): FetchResult? {
        val key = entityDiskKey(entity)
        var editor: DiskCache.Editor? = null
        return try {
            cache.openSnapshot(key)?.let { return cachedResult(cache, key, it) }
            editor = cache.openEditor(key) ?: return null
            val copied = acquireProviderStream(accessManager, entity.path).source().use { source ->
                cache.fileSystem.write(editor.data) { writeAll(source) }
            }
            if (copied != entity.size) throw IOException("图片读取长度变化：${entity.path} ($copied != ${entity.size})")
            editor.commitAndOpenSnapshot()?.let { cachedResult(cache, key, it) }
        } catch (t: Throwable) {
            editor?.let { runCatching { it.abort() } }
            if (t is CancellationException) throw t
            Timber.w(t, "图片缓存失败：${entity.path}")
            null
        }
    }

    class Factory(
        private val accessManager: AccessManager,
        private val fastPath: FdFastPath,
        private val demo: DemoMode,
    ) : Fetcher.Factory<ImageEntityModel> {
        override fun create(data: ImageEntityModel, options: Options, imageLoader: ImageLoader): Fetcher {
            return ImageEntityFetcher(data, options, accessManager, fastPath, imageLoader.diskCache, demo)
        }
    }
}

private class FilePathFetcher(
    private val data: FileAccessPath,
    private val options: Options,
    private val accessManager: AccessManager,
    private val fastPath: FdFastPath,
    private val demo: DemoMode,
) : Fetcher {
    override suspend fun fetch(): FetchResult {
        if (demo.current()) {
            return demoResult(data.seed, data.width, data.height, options)
        }
        // 应用自己能读的文件直接读
        val own = File(data.path)
        if (own.canRead()) {
            return SourceFetchResult(
                source = ImageSource(file = own.toOkioPath(), fileSystem = FileSystem.SYSTEM),
                mimeType = null,
                dataSource = DataSource.DISK,
            )
        }
        // 没有大小与时间，不存磁盘缓存，以免读到旧内容
        return fastPath.openRead(data.path)?.let(::fdResult) ?: streamResult(acquireProviderStream(accessManager, data.path))
    }

    class Factory(
        private val accessManager: AccessManager,
        private val fastPath: FdFastPath,
        private val demo: DemoMode,
    ) : Fetcher.Factory<FileAccessPath> {
        override fun create(data: FileAccessPath, options: Options, imageLoader: ImageLoader): Fetcher {
            return FilePathFetcher(data, options, accessManager, fastPath, demo)
        }
    }
}

/** 先查磁盘缓存，没有就打开视频取一帧（[VideoProbe.frame]）并存下 */
private class VideoFrameFetcher(
    private val data: VideoFrameModel,
    private val options: Options,
    private val fastPath: FdFastPath,
    private val diskCache: DiskCache?,
    private val demo: DemoMode,
) : Fetcher {
    override suspend fun fetch(): FetchResult {
        if (demo.current()) {
            val (w, h) = if (data.width > 0 && data.height > 0) data.width to data.height else 16 to 9
            return demoResult(data.path.hashCode().toLong(), w, h, options)
        }
        val key = "qalbum-video://${data.path}?size=${data.size}&mt=${data.mtime}"
        val cache = diskCache
        if (cache != null && options.diskCachePolicy.readEnabled) {
            runCatching { cache.openSnapshot(key) }.getOrNull()?.let { return cachedResult(cache, key, it) }
        }
        val own = File(data.path)
        val pfd = if (own.canRead()) {
            ParcelFileDescriptor.open(own, ParcelFileDescriptor.MODE_READ_ONLY)
        } else {
            if (!fastPath.awaitReady(BIND_WAIT_MS)) throw IOException("文件访问未就绪")
            fastPath.openRead(data.path) ?: throw IOException("视频打不开：${data.path}")
        }
        // 格子与播放页共用一份封面
        val frame = pfd.use { VideoProbe.frame(it.fileDescriptor, FRAME_PX) } ?: throw IOException("取不到视频画面：${data.path}")
        if (cache != null && options.diskCachePolicy.writeEnabled) {
            val editor = runCatching { cache.openEditor(key) }.getOrNull()
            if (editor != null) {
                try {
                    cache.fileSystem.write(editor.data) { frame.compress(Bitmap.CompressFormat.JPEG, 85, outputStream()) }
                    val snapshot = editor.commitAndOpenSnapshot()
                    if (snapshot != null) {
                        frame.recycle()
                        return cachedResult(cache, key, snapshot)
                    }
                } catch (ce: CancellationException) {
                    runCatching { editor.abort() }
                    throw ce
                } catch (t: Throwable) {
                    runCatching { editor.abort() }
                    Timber.w(t, "视频封面缓存写入失败")
                }
            }
        }
        return ImageFetchResult(image = frame.asImage(), isSampled = true, dataSource = DataSource.DISK)
    }

    class Factory(private val fastPath: FdFastPath, private val demo: DemoMode) : Fetcher.Factory<VideoFrameModel> {
        override fun create(data: VideoFrameModel, options: Options, imageLoader: ImageLoader): Fetcher =
            VideoFrameFetcher(data, options, fastPath, imageLoader.diskCache, demo)
    }

    private companion object {
        /** 封面的长边 */
        const val FRAME_PX = 480
        const val BIND_WAIT_MS = 5_000L
    }
}

private class VideoFrameKeyer(private val demo: DemoMode) : Keyer<VideoFrameModel> {
    override fun key(data: VideoFrameModel, options: Options): String =
        "qalbum-video://${data.path}?size=${data.size}&mt=${data.mtime}&vp=${options.size}" + demo.keySuffix()
}

/** 缓存键含大小与时间，文件变了自动失效 */
internal fun entityDiskKey(entity: ImageEntity): String =
    "qalbum://${entity.path}?size=${entity.size}&mt=${entity.mtime}"

/** 格子可以改读的更小版本，按优先顺序；只有按 QQ 缓存命名的图片有 */
internal fun smallerVersions(entity: ImageEntity, size: Size): List<String> {
    if (entity.sourceType == "chatthumb") return emptyList()
    val family = QqCachePaths.familyPaths(entity.path)
    if (family.size < 2) return emptyList()
    val thumbs = family.filter { "/chatthumb/" in it }
    val hd = thumbs.filter { QqCachePaths.stripAlias(it).endsWith("_hd") }
    val plain = thumbs.filterNot { QqCachePaths.stripAlias(it).endsWith("_hd") }
    val requested = listOf(size.width, size.height).mapNotNull { (it as? Dimension.Pixels)?.px }.maxOrNull() ?: Int.MAX_VALUE
    val tiny = if (requested <= SMALL_THUMB_PX) plain else emptyList()
    val preview = if (entity.sourceType == "chatraw") family.filter { "/chatimg/" in it } else emptyList()
    return tiny + hd + preview
}

/** 看图时 [entity] 的文件读不了，可以改读的其他版本，清晰的在前 */
internal fun otherVersions(entity: ImageEntity): List<String> = QqCachePaths.familyPaths(entity.path).filter { it != entity.path }.sortedBy { path ->
    when {
        "/chatraw/" in path -> 0
        "/chatimg/" in path -> 1
        QqCachePaths.stripAlias(path).endsWith("_hd") -> 2
        else -> 3
    }
}

/** QQ 普通缩略图的长边约 198 像素，格子更大时不用 */
private const val SMALL_THUMB_PX = 220

/** 内存缓存的键另加请求的尺寸，大图与小图互不顶替 */
private class ImageEntityKeyer(private val demo: DemoMode) : Keyer<ImageEntityModel> {
    override fun key(data: ImageEntityModel, options: Options): String =
        "${entityDiskKey(data.entity)}&vp=${options.size}" + (if (data.tile) "&tile" else "") + demo.keySuffix()
}

private class FilePathKeyer(private val demo: DemoMode) : Keyer<FileAccessPath> {
    override fun key(data: FileAccessPath, options: Options): String =
        "qalbum-path://${data.path}?vp=${options.size}" + demo.keySuffix()
}

/** 全局图片加载器；[fastPath] 与看图分块共用 */
internal fun buildImageLoader(
    context: Context,
    accessManager: AccessManager,
    fastPath: FdFastPath,
    demo: DemoMode,
): ImageLoader {
    val platform: PlatformContext = context
    return ImageLoader.Builder(platform)
        .memoryCachePolicy(CachePolicy.ENABLED)
        .diskCachePolicy(CachePolicy.ENABLED)
        .memoryCache {
            MemoryCache.Builder()
                .maxSizePercent(platform, 0.30)
                .build()
        }
        .diskCache {
            DiskCache.Builder()
                .directory(File(context.cacheDir, "image_cache").toOkioPath())
                // 只存连接就绪前读过的图与视频封面
                .maxSizeBytes(128L * 1024 * 1024)
                .build()
        }
        .crossfade(180)
        .components {
            // 动图解码；HEIF 由系统支持
            if (Build.VERSION.SDK_INT >= 28) {
                add(AnimatedImageDecoder.Factory())
            } else {
                add(GifDecoder.Factory())
            }
            add(ImageEntityKeyer(demo))
            add(FilePathKeyer(demo))
            add(ImageEntityFetcher.Factory(accessManager, fastPath, demo))
            add(FilePathFetcher.Factory(accessManager, fastPath, demo))
            add(VideoFrameKeyer(demo))
            add(VideoFrameFetcher.Factory(fastPath, demo))
        }
        .build()
}
