package com.xjw.qalbum.ui.imageloading

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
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
import com.xjw.qalbum.fileops.FileOpsClient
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
 * Coil3 自定义 Fetcher：图库/搜索/清理等网格缩略图与详情页原图的读取入口。
 *
 * 读取路径（快到慢）：
 * 1. AIDL fd 快路径（[FdFastPath]）→ 一次 binder 往返拿 ParcelFileDescriptor，解码器直接从它读，不拷一份；
 * 2. 快路径没就绪时先查磁盘缓存（由本文件的 fetcher 自行读写，Coil 内置的只服务网络 fetcher）；
 * 3. 再没有就经 provider（Shizuku shell / libsu）读 → 每图派生进程/串行 shell，读到后存进磁盘缓存，
 *    滑回来不再重走慢路径。
 *
 * 用法：UI 端用 `AsyncImage(model = ImageEntityModel(entity))`。
 *
 * [tile] 为真（网格小格子）时先读同一张图更小的版本：QQ 高清缩略图、原图对应的预览图（格子很小时也用普通缩略图），
 * 几十到几百 KB，比读几 MB 的原图快得多；都没有再读文件本身。看图页等需要原图的地方不设。
 */
data class ImageEntityModel(val entity: ImageEntity, val tile: Boolean = false)

/**
 * 直接传一个绝对路径（回收站里的文件等）。[demoSeed]、[width]、[height] 只给演示模式用：
 * 示意图按 [ImageEntity.demoSeed] 画（和图库里同一张图一样）、按原图比例画。
 */
data class FileAccessPath(val path: String, val demoSeed: Long = 0, val width: Int = 0, val height: Int = 0)

/** 视频封面：取一帧缩小后存进磁盘缓存，[size] 与 [mtime] 变了（文件被换掉）就重新取；[width]、[height] 只给演示模式用 */
data class VideoFrameModel(val path: String, val size: Long, val mtime: Long, val width: Int = 0, val height: Int = 0)

/** 演示模式的示意图按它画：同一张图的各个版本（原图、预览图、缩略图）画面一样 */
internal val ImageEntity.demoSeed: Long get() = variantGroup ?: id

internal val FileAccessPath.seed: Long get() = demoSeed.takeIf { it != 0L } ?: path.hashCode().toLong()

/** 演示模式：不读文件，返回按 [seed] 画的示意图（不进磁盘缓存） */
private fun demoResult(seed: Long, width: Int, height: Int, options: Options): FetchResult {
    val (w, h) = DemoImages.pixelSize(width, height, options.size, options.scale)
    return ImageFetchResult(image = DemoImages.render(seed, w, h).asImage(), isSampled = true, dataSource = DataSource.DISK)
}

/** 内存缓存 key 的后缀：演示模式的示意图和真图分开存 */
private fun DemoMode.keySuffix(): String = if (isOn) "&demo" else ""

/**
 * 特权 fd 快路径：进程级共享一份 [IFileOps] AIDL 绑定（引用计数由 [FileOpsClient] 管理，
 * 本持有者随进程存活不主动释放），每次读取一次 binder 往返经 openRead 拿 fd 直读，替代
 * 逐图 fork `cat` 进程（Shizuku）/单一 root shell 串行读（Root）。
 *
 * 绑定在独立 scope 异步进行：fetch 永不等待绑定（期间降级 provider 读），也不会因滑动取消
 * 把绑定协程一并取消；绑定失败按退避重试，binder 死亡/超时后失活并同样按退避重绑。
 */
internal class FdFastPath(
    private val accessManager: AccessManager,
    /** 一般是 [FileOpsClient.bind] */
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

    /** 返回 null = 快路径当前不可用或该文件打不开，调用方降级 provider 读 */
    suspend fun openRead(path: String): ParcelFileDescriptor? {
        val mode = accessManager.current().getAccessMode()
        var snapshot = bound.get()
        if (snapshot != null && snapshot.mode != mode) {
            if (bound.compareAndSet(snapshot, null)) snapshot.handle.close()
            snapshot = bound.get()
        }
        if (snapshot == null) {
            maybeBindAsync(mode)
            return null
        }
        return try {
            snapshot.handle.callWithTimeout(
                timeoutMs = OPEN_TIMEOUT_MS,
                onAbandoned = { pfd: ParcelFileDescriptor? -> pfd?.close() },
            ) { it.openRead(path) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            // binder 死亡 / 调用超时：失活当前绑定（并发失败只有一个生效），之后按退避重绑
            if (bound.compareAndSet(snapshot, null)) {
                snapshot.handle.close()
                Timber.w(t, "图片 fd 快路径失活，降级 provider 读")
            }
            null
        }
    }

    /**
     * 打开 App 时先连上：Shizuku 新起特权进程要两三秒，等进图库才连，第一屏只能逐张派生进程慢慢读。
     * Shizuku 的连接在 App 启动后稍晚才送到，等它一会儿；没授权的什么也不做。
     */
    suspend fun warmUp() {
        val access = accessManager.current()
        repeat(if (access.getAccessMode() == AccessMode.SHIZUKU) 10 else 1) {
            if (access.isAvailable()) return maybeBindAsync(access.getAccessMode())
            delay(300)
        }
    }

    /**
     * 等快路径就绪（最多 [timeoutMs]）：视频取帧只能读 fd（要能随机读），不像图片可以降级成 provider 流式读。
     */
    suspend fun awaitReady(timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val mode = accessManager.current().getAccessMode()
            if (bound.get()?.mode == mode) return true
            maybeBindAsync(mode)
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
        /** 单次 openRead 的 binder 超时：UI 路径不允许默认 30s 级挂起 */
        private const val OPEN_TIMEOUT_MS = 10_000L

        /** 绑定失败的重试退避：Shizuku/Root 未就绪时避免每个格子都触发一次绑定尝试 */
        private const val BIND_BACKOFF_MS = 10_000L
    }
}

/**
 * provider 兜底读的取消安全获取：readFile 在实现内部的 withContext 里派生 cat 进程/打开
 * su 流，调用协程恰在此窗口被取消时 withContext 会丢弃返回值——进程与 pipe fd 无人持有，
 * 只能等 GC finalizer 兜底。先以 NonCancellable 保证流完整送达，再自查取消：确已取消则
 * 先关流再照常抛出。
 */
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

/** 特权进程打开的文件：带上 fd，Android 10 起解码器直接从它读，不先拷一份（以下的从流里读） */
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
        // 更小的版本不一定在：打不开只多一次 binder 往返；QQ 留下的空文件也跳过
        val smaller = if (data.tile) smallerVersions(entity, options.size) else emptyList()
        for (path in smaller + entity.path) {
            val file = fastPath.openRead(path) ?: continue
            if (file.statSize > 0) return fdResult(file)
            file.close()
        }
        diskCache?.let { cachedByProvider(it, entity) }?.let { return it }
        return streamResult(acquireProviderStream(accessManager, entity.path))
    }

    /** 磁盘缓存里的那份，没有就经 provider 读来存下；存不了返回 null，不挡住显示 */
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
        // App 自己能读的文件（回收站里复制进来的图、缩略图等）直接读，不经特权进程
        val own = File(data.path)
        if (own.canRead()) {
            return SourceFetchResult(
                source = ImageSource(file = own.toOkioPath(), fileSystem = FileSystem.SYSTEM),
                mimeType = null,
                dataSource = DataSource.DISK,
            )
        }
        // 裸路径无 size/mtime 版本信息，不落磁盘缓存（避免文件原位替换后读到陈旧内容）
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

/**
 * 视频封面：先查磁盘缓存，没有就经 fd 快路径打开视频取一帧（[VideoProbe.frame]），存成 JPEG 放进磁盘缓存。
 * App 自己读得到的文件直接打开。
 */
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
        // 固定按 FRAME_PX 取帧存缓存：格子与看视频时的封面共用一份，再由解码按各自的大小缩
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
        /** 封面长边上限：格子最大也就三四百像素 */
        const val FRAME_PX = 480
        const val BIND_WAIT_MS = 5_000L
    }
}

private class VideoFrameKeyer(private val demo: DemoMode) : Keyer<VideoFrameModel> {
    override fun key(data: VideoFrameModel, options: Options): String =
        "qalbum-video://${data.path}?size=${data.size}&mt=${data.mtime}&vp=${options.size}" + demo.keySuffix()
}

/** 磁盘缓存 key：同一文件只存一份源字节，size+mtime 版本化（文件被替换后自动失效） */
internal fun entityDiskKey(entity: ImageEntity): String =
    "qalbum://${entity.path}?size=${entity.size}&mt=${entity.mtime}"

/**
 * 网格格子可以改读的同一张图更小的版本，按优先顺序：格子很小时的普通缩略图（长边约 198px）、高清缩略图、
 * 原图对应的预览图。只有 QQ 缓存命名的图片有（见 QqCachePaths.familyPaths），缩略图本身不再找。
 */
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

/** QQ 普通缩略图长边约 198px：格子不超过这么大时才用它 */
private const val SMALL_THUMB_PX = 220

/** 内存缓存 key 在磁盘 key 之上追加请求尺寸：网格小图与详情页大图各自命中，互不顶替；格子读的是小版本，再加标记 */
private class ImageEntityKeyer(private val demo: DemoMode) : Keyer<ImageEntityModel> {
    override fun key(data: ImageEntityModel, options: Options): String =
        "${entityDiskKey(data.entity)}&vp=${options.size}" + (if (data.tile) "&tile" else "") + demo.keySuffix()
}

private class FilePathKeyer(private val demo: DemoMode) : Keyer<FileAccessPath> {
    override fun key(data: FileAccessPath, options: Options): String =
        "qalbum-path://${data.path}?vp=${options.size}" + demo.keySuffix()
}

/**
 * 构造 QAlbum 全局 ImageLoader，带磁盘缓存 + 自定义 Fetcher + 动画解码；[fastPath] 与看图分块解码（[ImageTileSources]）共用。
 * 演示模式（[demo]）下各 fetcher 不读文件，返回示意图。
 */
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
                .maxSizePercent(platform, 0.30)  // 内存缓存占 30%
                .build()
        }
        .diskCache {
            DiskCache.Builder()
                .directory(File(context.cacheDir, "image_cache").toOkioPath())
                // 只存快路径没就绪时读过的图和视频封面
                .maxSizeBytes(128L * 1024 * 1024)
                .build()
        }
        .crossfade(180)
        .components {
            // 动画解码（GIF / Animated WebP）；HEIF 由系统 BitmapFactory 直接支持
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                add(AnimatedImageDecoder.Factory())
            } else {
                add(GifDecoder.Factory())
            }
            // 自定义 fetcher + keyer
            add(ImageEntityKeyer(demo))
            add(FilePathKeyer(demo))
            add(ImageEntityFetcher.Factory(accessManager, fastPath, demo))
            add(FilePathFetcher.Factory(accessManager, fastPath, demo))
            add(VideoFrameKeyer(demo))
            add(VideoFrameFetcher.Factory(fastPath, demo))
        }
        .build()
}
