package com.xjw.qalbum.service.cleanup

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.ParcelFileDescriptor
import androidx.room.withTransaction
import com.xjw.qalbum.access.AccessManager
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.data.db.entity.OriginalBackupEntity
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.fileops.BoundFileOps
import com.xjw.qalbum.fileops.FileOpsClient
import com.xjw.qalbum.fileops.FileOpsImpl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 原图压缩：转正、缩到长边上限后重新编码成 JPEG，原地替换。QQ 按内容解码、不核对 MD5，压缩后照常显示。
 *
 * 替换由特权进程一次完成（[FileOpsImpl.replaceFileChecked]），修改时间不变。之前写一条 pending 日志，
 * 中断后由 [reconcile] 收尾；
 * 替换后日志转为压缩记录，原图备份到期前可以还原。
 */
class OriginalCompressor(
    private val context: Context,
    private val db: AppDatabase,
    private val accessManager: AccessManager,
    private val fileOpsClient: FileOpsClient,
    private val settings: SettingsRepository,
    /** 测试用：代替按访问方式绑定的文件服务 */
    private val bindOverride: (suspend () -> BoundFileOps?)? = null,
) {
    private val images = db.imageDao()
    private val backups = db.originalBackupDao()
    private val mutex = Mutex()

    /** 启动对账只清理这之前留下的临时文件，不误删正在对比的结果 */
    private val startedAt = System.currentTimeMillis()

    private val backupDir: File by lazy {
        File(context.getExternalFilesDir(null) ?: context.filesDir, "originals").apply { mkdirs() }
    }

    private val workDir: File by lazy {
        File(context.externalCacheDir ?: context.cacheDir, "compress").apply { mkdirs() }
    }

    private val _changes = MutableSharedFlow<Set<Long>>(extraBufferCapacity = 16)

    /** 文件被替换或还原的图片 id，看图页据此刷新 */
    val changes: SharedFlow<Set<Long>> = _changes.asSharedFlow()

    /** [skipped] 是无需或无法压缩的张数，[problems] 是没能处理的张数与原因 */
    data class Outcome(val compressed: Int = 0, val skipped: Int = 0, val problems: Map<SkipReason, Int> = emptyMap(), val savedBytes: Long = 0) {
        val failed: Int get() = problems.values.sum()

        operator fun plus(other: Outcome) = Outcome(
            compressed + other.compressed, skipped + other.skipped, problems.merge(other.problems), savedBytes + other.savedBytes,
        )
    }

    private fun failed(reason: SkipReason, count: Int = 1) = Outcome(problems = mapOf(reason to count))

    /** 压缩好、还没替换原图的结果，[file] 在缓存目录。[originalWidth]、[originalHeight] 是解码时的尺寸，库里的可能不准 */
    data class Prepared(
        val image: ImageEntity,
        val file: File,
        val size: Long,
        val width: Int,
        val height: Int,
        val quality: Int,
        val originalWidth: Int,
        val originalHeight: Int,
    ) {
        val savedBytes: Long get() = image.size - size

        /** PNG 压缩后存成 JPEG，文件名不变 */
        val fromPng: Boolean get() = image.mime == "image/png"
    }

    sealed interface Preview {
        val image: ImageEntity

        data class Ready(val prepared: Prepared) : Preview {
            override val image: ImageEntity get() = prepared.image
        }

        /** 不能压缩；[worthless] 为真表示压缩没有意义，直接压缩时记为不划算；[problem] 是读不了或变过的 */
        data class Unavailable(override val image: ImageEntity, val reason: String, val worthless: Boolean = false, val problem: SkipReason? = null) : Preview {
            constructor(image: ImageEntity, problem: SkipReason) :
                this(image, if (problem == SkipReason.CHANGED) "${problem.text}，请重新扫描" else problem.text, problem = problem)
        }
    }

    /** 不能压缩的原因，能压缩时为 null */
    fun unsupportedReason(image: ImageEntity): String? = when {
        image.status != "active" && image.status != "archived" -> "图片已不在图库"
        image.sourceType == "chatthumb" -> "不支持缩略图"
        image.isAnimated || image.mime == "image/gif" -> "不支持动图"
        image.mime != "image/jpeg" && image.mime != "image/png" -> "仅支持 JPEG 和 PNG"
        image.optimized == COMPRESSED -> "已压缩过"
        else -> null
    }

    /** 文件访问没就绪的原因 */
    suspend fun accessError(): String? {
        if (bindOverride != null) return null
        return withContext(Dispatchers.IO) { if (accessManager.current().isAvailable()) null else NO_ACCESS }
    }

    // ---- 先对比，再替换 ----

    /** 逐张压缩到缓存目录，不动原图；[onProgress] 为已处理的张数 */
    suspend fun prepare(
        targets: List<ImageEntity>, quality: Int, maxSide: Int, onProgress: (Int) -> Unit = {},
    ): List<Preview> = withContext(Dispatchers.IO) {
        withBound { bound ->
            val previews = ArrayList<Preview>(targets.size)
            try {
                targets.forEachIndexed { index, image ->
                    currentCoroutineContext().ensureActive()
                    previews += try {
                        prepareOne(bound, image, quality, maxSide)
                    } catch (e: OutOfMemoryError) {
                        Timber.w(e, "Compress: out of memory preparing ${image.id}")
                        Preview.Unavailable(image, "图片过大，内存不足")
                    }
                    onProgress(index + 1)
                }
            } catch (e: Exception) {
                // 取消或出错时删掉已压好的临时文件
                discard(previews.mapNotNull { (it as? Preview.Ready)?.prepared })
                throw e
            }
            previews
        } ?: targets.map { Preview.Unavailable(it, NO_ACCESS) }
    }

    /** 用对比结果替换原图，期间文件变过的跳过 */
    suspend fun apply(prepared: List<Prepared>, onProgress: (Int) -> Unit = {}): Outcome = withContext(Dispatchers.IO) {
        try {
            mutex.withLock {
                withBound { bound ->
                    val keep = settings.compressKeepOriginal.first()
                    val expiresAt = expiry()
                    val changed = HashSet<Long>()
                    var outcome = Outcome()
                    prepared.forEachIndexed { index, item ->
                        currentCoroutineContext().ensureActive()
                        val one = replace(bound, item, keep, expiresAt)
                        if (one.compressed > 0) changed += item.image.id
                        outcome += one
                        onProgress(index + 1)
                    }
                    if (changed.isNotEmpty()) _changes.tryEmit(changed)
                    outcome
                } ?: failed(SkipReason.DISCONNECTED, prepared.size)
            }
        } finally {
            discard(prepared)
        }
    }

    /** 删掉缓存里的压缩文件 */
    fun discard(prepared: Collection<Prepared>) {
        prepared.forEach { it.file.delete() }
    }

    // ---- 直接压缩 ----

    /** 逐张压缩并替换；省不到一成或无法解码的记为不划算，规则不再列出 */
    suspend fun compress(
        ids: List<Long>, quality: Int, maxSide: Int, onProgress: (Int) -> Unit = {},
    ): Outcome = withContext(Dispatchers.IO) {
        mutex.withLock {
            withBound { bound ->
                val keep = settings.compressKeepOriginal.first()
                val expiresAt = expiry()
                val changed = HashSet<Long>()
                var outcome = Outcome()
                ids.forEachIndexed { index, id ->
                    currentCoroutineContext().ensureActive()
                    val one = try {
                        compressOne(bound, id, quality, maxSide, keep, expiresAt)
                    } catch (e: OutOfMemoryError) {
                        Timber.w(e, "Compress: out of memory, skip $id")
                        failed(SkipReason.FAILED)
                    }
                    if (one.compressed > 0) changed += id
                    outcome += one
                    onProgress(index + 1)
                }
                if (changed.isNotEmpty()) _changes.tryEmit(changed)
                outcome
            } ?: failed(SkipReason.DISCONNECTED, ids.size)
        }
    }

    private suspend fun compressOne(bound: BoundFileOps, id: Long, quality: Int, maxSide: Int, keep: Boolean, expiresAt: Long): Outcome {
        val image = images.getById(id) ?: return Outcome(skipped = 1)
        return when (val preview = prepareOne(bound, image, quality, maxSide)) {
            is Preview.Unavailable -> {
                if (preview.worthless) images.markOptimized(id, NOT_WORTH)
                preview.problem?.let(::failed) ?: Outcome(skipped = 1)
            }
            is Preview.Ready -> {
                val prepared = preview.prepared
                try {
                    if (prepared.size > image.size * MAX_RATIO) {
                        images.markOptimized(id, NOT_WORTH)
                        Outcome(skipped = 1)
                    } else {
                        replace(bound, prepared, keep, expiresAt)
                    }
                } finally {
                    prepared.file.delete()
                }
            }
        }
    }

    // ---- 压缩与替换 ----

    private suspend fun prepareOne(bound: BoundFileOps, image: ImageEntity, quality: Int, maxSide: Int): Preview {
        unsupportedReason(image)?.let { return Preview.Unavailable(image, it) }
        diskStamp(bound, image) { return Preview.Unavailable(image, it) }
        val original = readAll(bound, image.path) ?: return Preview.Unavailable(image, SkipReason.DENIED)
        if (original.size.toLong() != image.size) return Preview.Unavailable(image, SkipReason.CHANGED)
        var problem: Problem? = null
        val encoded = encode(original, quality, maxSide) { problem = it }
            ?: return Preview.Unavailable(image, (problem ?: Problem.UNDECODABLE).text, worthless = true)
        if (encoded.bytes.size >= image.size) return Preview.Unavailable(image, "压缩后未变小", worthless = true)
        val file = File(File(workDir, "preview").apply { mkdirs() }, "${image.id}-q$quality-${System.nanoTime()}.jpg")
        file.writeBytes(encoded.bytes)
        return Preview.Ready(
            Prepared(
                image, file, encoded.bytes.size.toLong(), encoded.width, encoded.height, quality,
                originalWidth = encoded.sourceWidth, originalHeight = encoded.sourceHeight,
            ),
        )
    }

    /** 原地替换：库里与磁盘上必须还是压缩时那个文件 */
    private suspend fun replace(bound: BoundFileOps, item: Prepared, keep: Boolean, expiresAt: Long): Outcome {
        val image = item.image
        val current = images.getById(image.id) ?: return failed(SkipReason.CHANGED)
        if (current.size != image.size || current.mtime != image.mtime || unsupportedReason(current) != null) return failed(SkipReason.CHANGED)
        val stamp = diskStamp(bound, image) { return failed(it) }
        if (!item.file.isFile || item.file.length() != item.size) return failed(SkipReason.LOST)

        // 旧记录作废，例如压缩后 QQ 又重新下载了原图
        backups.getByImageId(image.id)?.let { stale -> discard(bound, stale) }
        val extension = if (image.mime == "image/png") "png" else "jpg"
        val now = System.currentTimeMillis()
        val backupPath = if (keep) File(backupDir, "${image.id}_$now.$extension").path else null
        val record = OriginalBackupEntity(
            imageId = image.id, path = image.path, backupPath = backupPath,
            originalSize = image.size, originalMtime = image.mtime,
            originalWidth = item.originalWidth, originalHeight = item.originalHeight,
            compressedSize = item.size, compressedWidth = item.width, compressedHeight = item.height,
            createdAt = now, expiresAt = expiresAt, state = STATE_PENDING, quality = item.quality,
            originalMime = image.mime,
            // 不保留原图时替换完就腾出了空间，保留的等备份删掉
            freedAt = if (backupPath == null) now else null,
        )
        val recordId = backups.insert(record)
        return try {
            val code = ParcelFileDescriptor.open(item.file, ParcelFileDescriptor.MODE_READ_ONLY).use { content ->
                bound.callWithTimeout(timeoutMs = REPLACE_TIMEOUT_MS) {
                    it.replaceFileChecked(image.path, content, backupPath.orEmpty(), stamp, image.mtime)
                }
            }
            withContext(NonCancellable) {
                if (code == FileOpsImpl.REPLACE_OK) {
                    finishReplace(record.copy(id = recordId))
                    Outcome(compressed = 1, savedBytes = image.size - item.size)
                } else {
                    backups.delete(recordId)
                    failed(SkipReason.ofWrite(code)!!)
                }
            }
        } catch (e: Exception) {
            // 结果未知，日志留给启动对账
            Timber.w(e, "Compress: replace failed for ${image.id}")
            failed(SkipReason.DISCONNECTED)
        }
    }

    /** 替换完成：写回大小与宽高，日志转为压缩记录 */
    private suspend fun finishReplace(record: OriginalBackupEntity) {
        db.withTransaction {
            images.applyOptimization(
                record.imageId, record.compressedSize, record.compressedWidth, record.compressedHeight,
                COMPRESSED, JPEG, record.originalSize, record.originalMtime, System.currentTimeMillis(),
            )
            backups.markReady(record.id)
        }
    }

    /** 返回磁盘上这个文件的 stamp，与库里不一致或读不了时由 [onProblem] 直接返回 */
    private suspend inline fun diskStamp(bound: BoundFileOps, image: ImageEntity, onProblem: (SkipReason) -> Nothing): String {
        val state = bound.callWithTimeout { it.statFiles(arrayOf(image.path)) }.single().split('|')
        if (state[0] == "E") onProblem(SkipReason.DENIED)
        if (state[0] != "S" || !image.isSameFile(state[1].toLong(), state[2].toLong())) onProblem(SkipReason.CHANGED)
        return state[3]
    }

    private suspend fun expiry(): Long = System.currentTimeMillis() + settings.quarantineRetentionDays.first() * DAY_MS

    // ---- 还原 / 删除备份 ----

    /** 把备份写回原位置并删除压缩记录，成功时为 null，否则返回原因 */
    suspend fun restore(imageId: Long): SkipReason? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val record = backups.getByImageId(imageId)?.takeIf { it.state == STATE_READY && it.backupPath != null }
                ?: return@withLock SkipReason.LOST
            var problem: SkipReason? = SkipReason.DISCONNECTED
            withBound { bound ->
                val state = bound.callWithTimeout { it.statFiles(arrayOf(record.path)) }.first().split('|')
                val stamp = when {
                    state[0] == "S" && state[1].toLongOrNull() == record.compressedSize -> state[3]
                    // 压缩后的文件已被清掉或永久删除，原图直接放回；还在回收站里的不行
                    state[0] == "M" && images.getById(imageId)?.status != "quarantined" -> ""
                    else -> {
                        problem = when (state[0]) { "M" -> SkipReason.IN_TRASH; "E" -> SkipReason.DENIED; else -> SkipReason.CHANGED }
                        return@withBound
                    }
                }
                if (backups.markRestoring(record.id) != 1) return@withBound
                val code = try {
                    bound.callWithTimeout(timeoutMs = REPLACE_TIMEOUT_MS) {
                        it.restoreFileChecked(record.backupPath!!, record.path, stamp, record.originalMtime)
                    }
                } catch (e: Exception) {
                    Timber.w(e, "Compress: restore failed for $imageId")
                    return@withBound
                }
                withContext(NonCancellable) {
                    problem = SkipReason.ofWrite(code)
                    if (problem == null) {
                        finishRestore(record)
                        _changes.tryEmit(setOf(imageId))
                    } else {
                        backups.rollbackRestoring(record.id)
                    }
                }
            }
            problem
        }
    }

    private suspend fun finishRestore(record: OriginalBackupEntity) {
        db.withTransaction {
            images.restoreDeleted(record.imageId, record.path)
            // 还原后不再列入压缩规则
            images.applyOptimization(
                record.imageId, record.originalSize, record.originalWidth, record.originalHeight,
                NOT_WORTH, record.originalMime ?: JPEG, record.compressedSize, record.originalMtime, System.currentTimeMillis(),
            )
            images.reviveByIds(listOf(record.imageId))
            backups.delete(record.id)
        }
    }

    /** 删除原图备份，保留压缩记录，返回张数 */
    suspend fun purge(records: List<OriginalBackupEntity>): Int = withContext(Dispatchers.IO) {
        mutex.withLock { records.chunked(PURGE_CHUNK).sumOf { deleteBackups(it) } }
    }

    suspend fun purgeByImageIds(imageIds: Collection<Long>): Int =
        purge(imageIds.mapNotNull { backups.getByImageId(it) }.filter { it.state == STATE_READY && it.backupPath != null })

    suspend fun purgeAll(onProgress: (Int) -> Unit = {}): Int {
        val last = backups.lastId()
        var afterId = 0L
        var purged = 0
        while (true) {
            val page = backups.listReady(afterId, PURGE_CHUNK, last)
            if (page.isEmpty()) break
            afterId = page.last().id
            purged += purge(page)
            onProgress(purged)
        }
        return purged
    }

    /** 删除到期的原图备份，由 QuarantinePurgeWorker 每天执行 */
    suspend fun purgeExpired(): Int {
        val now = System.currentTimeMillis()
        var afterId = 0L
        var purged = 0
        while (true) {
            val page = backups.listExpired(now, afterId, PURGE_CHUNK)
            if (page.isEmpty()) break
            afterId = page.last().id
            purged += purge(page)
        }
        return purged
    }

    /** 备份在应用自己的目录里，直接删，不需要文件访问；删不掉的再交给特权进程 */
    private suspend fun deleteBackups(records: List<OriginalBackupEntity>): Int {
        val (gone, left) = records.filter { it.backupPath != null }.partition { File(it.backupPath!!).run { delete() || !exists() } }
        val deleted = if (left.isEmpty()) null else runCatching {
            withBound { bound -> bound.callWithTimeout { it.deleteFiles(left.map { r -> r.backupPath!! }.toTypedArray()) } }
        }.getOrNull()
        val done = (gone + left.filterIndexed { i, _ -> deleted?.get(i) == true }).map { it.id }
        if (done.isNotEmpty()) backups.clearBackupPaths(done, System.currentTimeMillis())
        return done.size
    }

    private suspend fun discard(bound: BoundFileOps, record: OriginalBackupEntity) {
        record.backupPath?.let { path -> runCatching { bound.callWithTimeout { it.deleteFiles(arrayOf(path)) } } }
        backups.delete(record.id)
    }

    // ---- 启动对账 ----

    /** 处理中断的压缩与还原，按原位置文件的实际大小判断进行到哪一步 */
    suspend fun reconcile(): Int = withContext(Dispatchers.IO) {
        mutex.withLock {
            withBound { bound ->
                var afterId = 0L
                var count = 0
                while (true) {
                    val page = backups.listUnfinished(afterId, PURGE_CHUNK)
                    if (page.isEmpty()) break
                    afterId = page.last().id
                    val states = bound.callWithTimeout { it.statFiles(page.map { r -> r.path }.toTypedArray()) }
                    page.forEachIndexed { i, record ->
                        val parts = states.getOrNull(i)?.split('|').orEmpty()
                        val size = if (parts.firstOrNull() == "S") parts.getOrNull(1)?.toLongOrNull() else null
                        when (record.state) {
                            STATE_PENDING ->
                                if (size == record.compressedSize || size == null && finishRename(bound, record)) finishReplace(record)
                                else discard(bound, record)
                            STATE_RESTORING -> when (size) {
                                record.originalSize -> {
                                    finishRestore(record)
                                    record.backupPath?.let { path -> runCatching { bound.callWithTimeout { it.deleteFiles(arrayOf(path)) } } }
                                }
                                // 还没写回去，备份留着
                                null, record.compressedSize -> backups.rollbackRestoring(record.id)
                                else -> discard(bound, record)
                            }
                        }
                        count++
                    }
                }
                cleanTempFiles()
                count
            } ?: 0
        }
    }

    /** 直接访问不能改名覆盖，替换时可能停在旧文件已删、新文件还没改名 */
    private suspend fun finishRename(bound: BoundFileOps, record: OriginalBackupEntity): Boolean {
        val temp = record.path + FileOpsImpl.TEMP_SUFFIX
        val state = bound.callWithTimeout { it.statFiles(arrayOf(temp)) }.single().split('|')
        return state[0] == "S" && state[1].toLong() == record.compressedSize &&
            bound.callWithTimeout { it.moveFilesChecked(arrayOf(temp), arrayOf(record.path), arrayOf(state[3])) }.single()
    }

    private fun cleanTempFiles() {
        workDir.walkBottomUp().filter { it != workDir }.forEach { file ->
            if (file.isDirectory) file.delete() else if (file.lastModified() < startedAt) file.delete()
        }
    }

    private suspend fun <T> withBound(block: suspend (BoundFileOps) -> T): T? {
        val bound = bindOverride?.invoke() ?: run {
            val provider = accessManager.current()
            if (!provider.isAvailable()) return null
            fileOpsClient.bind(provider.getAccessMode())
        } ?: return null
        return try {
            block(bound)
        } finally {
            bound.close()
        }
    }

    private suspend fun readAll(bound: BoundFileOps, path: String): ByteArray? {
        val pfd = bound.callWithTimeout(onAbandoned = { it?.close() }) { it.openRead(path) } ?: return null
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                if (total > MAX_INPUT_BYTES) return null
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
    }

    /** [sourceWidth]、[sourceHeight] 是原图按显示方向的尺寸 */
    internal class Encoded(val bytes: ByteArray, val width: Int, val height: Int, val sourceWidth: Int, val sourceHeight: Int)

    /** 不能压缩的原因 */
    internal enum class Problem(val text: String) {
        UNDECODABLE("无法解码"),
        ANIMATED("不支持动图"),
        TRANSPARENT("不支持透明 PNG"),
    }

    companion object {
        /** optimized 列：已压缩、无需压缩 */
        const val COMPRESSED = 1
        const val NOT_WORTH = 2

        /** 至少要比原来小一成才替换 */
        private const val MAX_RATIO = 0.9

        private const val JPEG = "image/jpeg"
        private const val NO_ACCESS = "文件访问未授权，请前往「设置 → 文件访问」"

        private const val STATE_PENDING = "pending"
        private const val STATE_READY = "ready"
        private const val STATE_RESTORING = "restoring"
        private const val PURGE_CHUNK = 200
        private const val DAY_MS = 24L * 60 * 60 * 1000
        private const val REPLACE_TIMEOUT_MS = 60_000L
        private const val MAX_INPUT_BYTES = 80L * 1024 * 1024

        /**
         * 按 EXIF 方向转正、缩到长边 [maxSide]（0 为不缩小），以 [quality] 编码成 JPEG；压不了时回调原因并返回 null。
         * 动画 PNG 与有透明像素的不处理
         */
        internal fun encode(bytes: ByteArray, quality: Int, maxSide: Int, onProblem: (Problem) -> Unit = {}): Encoded? {
            val png = isPng(bytes)
            if (png && isAnimatedPng(bytes)) {
                onProblem(Problem.ANIMATED)
                return null
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                onProblem(Problem.UNDECODABLE)
                return null
            }
            val longSide = maxOf(bounds.outWidth, bounds.outHeight)
            var sample = 1
            if (maxSide > 0) while (longSide / (sample * 2) >= maxSide) sample *= 2
            val decoded = BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size,
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                },
            ) ?: run {
                onProblem(Problem.UNDECODABLE)
                return null
            }
            if (png && hasTransparency(decoded)) {
                decoded.recycle()
                onProblem(Problem.TRANSPARENT)
                return null
            }
            val orientation = orientation(bytes)
            // 转 90° 的几种方向，宽高互换
            val upright = orientation !in ExifInterface.ORIENTATION_TRANSPOSE..ExifInterface.ORIENTATION_ROTATE_270
            val sourceWidth = if (upright) bounds.outWidth else bounds.outHeight
            val sourceHeight = if (upright) bounds.outHeight else bounds.outWidth
            var bitmap = oriented(decoded, orientation)
            val currentLong = maxOf(bitmap.width, bitmap.height)
            if (maxSide in 1 until currentLong) {
                val scale = maxSide.toFloat() / currentLong
                val scaled = Bitmap.createScaledBitmap(
                    bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1), (bitmap.height * scale).toInt().coerceAtLeast(1), true,
                )
                if (scaled !== bitmap) bitmap.recycle()
                bitmap = scaled
            }
            return try {
                val out = ByteArrayOutputStream(bytes.size / 3)
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) return null
                val encoded = out.toByteArray()
                // 确认写回去的是完整可读的图，QQ 解码失败会删掉缓存
                val check = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(encoded, 0, encoded.size, check)
                if (check.outWidth != bitmap.width || check.outHeight != bitmap.height) null
                else Encoded(encoded, bitmap.width, bitmap.height, sourceWidth, sourceHeight)
            } finally {
                bitmap.recycle()
            }
        }

        private fun isPng(bytes: ByteArray) = bytes.size >= 8 && (bytes[0].toInt() and 0xFF) == 0x89 &&
            bytes[1] == 'P'.code.toByte() && bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte()

        /** 动画 PNG 在图像数据之前有 acTL 块 */
        private fun isAnimatedPng(bytes: ByteArray): Boolean {
            var offset = 8
            while (offset + 8 <= bytes.size) {
                val length = ((bytes[offset].toInt() and 0xFF) shl 24) or ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
                    ((bytes[offset + 2].toInt() and 0xFF) shl 8) or (bytes[offset + 3].toInt() and 0xFF)
                when (String(bytes, offset + 4, 4, Charsets.ISO_8859_1)) {
                    "acTL" -> return true
                    "IDAT" -> return false
                }
                if (length < 0) return false
                offset += 12 + length
            }
            return false
        }

        /** 有没有透明像素 */
        private fun hasTransparency(bitmap: Bitmap): Boolean {
            if (!bitmap.hasAlpha()) return false
            val row = IntArray(bitmap.width)
            for (y in 0 until bitmap.height) {
                bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
                if (row.any { it ushr 24 != 0xFF }) return true
            }
            return false
        }

        private fun orientation(bytes: ByteArray): Int = try {
            ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }

        private fun oriented(src: Bitmap, orientation: Int): Bitmap {
            val m = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
                else -> return src
            }
            val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
            if (out !== src) src.recycle()
            return out
        }
    }
}
