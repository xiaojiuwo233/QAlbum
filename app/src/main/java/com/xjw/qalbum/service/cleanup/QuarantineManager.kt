package com.xjw.qalbum.service.cleanup

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.ParcelFileDescriptor
import androidx.room.withTransaction
import com.xjw.qalbum.access.AccessManager
import com.xjw.qalbum.access.FileAccessProvider
import com.xjw.qalbum.analytics.Analytics
import com.xjw.qalbum.analytics.deleted
import com.xjw.qalbum.analytics.elapsedMs
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.StatsCache
import com.xjw.qalbum.data.db.StatsCache.Companion.holding
import com.xjw.qalbum.data.db.dao.CleanupDao
import com.xjw.qalbum.data.db.dao.ImageDao
import com.xjw.qalbum.data.db.dao.QqScopeIds
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.data.db.entity.QuarantineEntity
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.fileops.BoundFileOps
import com.xjw.qalbum.fileops.FileOpsClient
import com.xjw.qalbum.qq.QqSourceScope
import com.xjw.qalbum.service.cleanup.LinkedPictureOperations.RestoreOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 回收站：删除的图片移到应用的外部目录，到期前可以恢复，由 QuarantinePurgeWorker 定期清理。
 *
 * 移动前先写 pending 日志，进程退出后由 [reconcilePending] 继续完成或回滚。
 * Root 移进来的文件应用读不了，所以回收站显示的缩略图由应用自己生成。
 */
class QuarantineManager(
    private val context: Context,
    private val accessManager: AccessManager,
    private val db: AppDatabase,
    private val imageDao: ImageDao,
    private val cleanupDao: CleanupDao,
    private val settings: SettingsRepository,
    private val fileOpsClient: FileOpsClient,
    private val archive: ArchiveManager,
    /** 删除期间暂停统计 */
    private val statsCache: StatsCache? = null,
    private val analytics: Analytics? = null,
) {

    /** 外部存储不可用时用内部目录 */
    private val rootDir: File by lazy {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        File(base, "quarantine").apply { if (!exists()) mkdirs() }
    }

    private val thumbDir: File by lazy {
        File(rootDir, "thumb").apply { if (!exists()) mkdirs() }
    }

    /** 正在移动、恢复或清除的图片。同一张图不能同时操作两次，否则会把刚移好的文件当成半截文件删掉 */
    private val inFlight: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    /** 删除确认弹窗的数据，只查库不碰文件。「共用」的判断与执行时一致；[includeArchived] 时归档不算保护 */
    suspend fun deleteFacts(ids: Collection<Long>, scope: QqSourceScope? = null, includeArchived: Boolean = false): PictureDeleteFacts =
        withContext(Dispatchers.IO) {
            val rows = ids.distinct().chunked(SQL_CHUNK).flatMap { imageDao.deleteFactRows(it) }
            val members = rows.mapNotNullTo(HashSet()) { it.variantGroup }.chunked(SQL_CHUNK)
                .flatMap { imageDao.familyMemberSizes(it, includeArchived) }
            val families = members.groupBy { it.variantGroup }
            fun protected(row: ImageDao.DeleteFactRow) = row.isArchived && !includeArchived
            val open = rows.filterNot(::protected)
            val sources = db.qqSourceDao()
            val projected = projectedScope(scope)
            val sharedIds = open.map { it.id }.chunked(PATH_CHUNK).flatMapTo(HashSet()) { page ->
                when {
                    projected == null ->
                        if (scope == null) sources.idsInSeveralContexts(page) else sources.idsOutsideScope(page, scope.groupKey, scope.senderKey)
                    scope == null -> sources.idsInSeveralProjectedContexts(page)
                    else -> sources.idsOutsideProjectedScope(page, projected.conversationId, projected.senderId)
                }
            }
            fun sizeOf(selected: List<ImageDao.DeleteFactRow>) = PictureDeleteFacts.Size(
                own = selected.sumOf { it.size },
                linked = (selected.map { it.id to it.size } + selected.mapNotNullTo(HashSet()) { it.variantGroup }
                    .flatMap { families[it].orEmpty() }.map { it.id to it.size }).toMap().values.sum(),
            )
            PictureDeleteFacts(
                count = rows.size,
                withVersions = rows.count { row -> families[row.variantGroup].orEmpty().any { it.id != row.id } },
                protectedCount = rows.count(::protected),
                shared = open.count { it.id in sharedIds },
                exclusiveSize = sizeOf(open.filterNot { it.id in sharedIds }),
                size = sizeOf(open),
                accessError = fileAccessError(),
            )
        }

    /**
     * 「共用」能按去重后的投影判断时返回 [scope] 对应的分类 id，否则为 null，只能逐条消息核对，热门表情会很慢。
     * 投影与关联一致才能用：没在等重建、没有读取进行到一半、分类已经建好
     */
    private suspend fun projectedScope(scope: QqSourceScope?): QqScopeIds? {
        val sources = db.qqSourceDao()
        if (sources.cacheDirty() || settings.qqReadBaseline.first() != null) return null
        val conversation = scope?.groupKey?.let { sources.facetId(0, it) ?: return null }
        val sender = scope?.senderKey?.let { sources.facetId(1, it) ?: return null }
        return QqScopeIds(conversation, sender)
    }

    /** 文件访问没就绪时返回原因 */
    suspend fun fileAccessError(): String? = withContext(Dispatchers.IO) {
        if (accessManager.current().isAvailable()) null else "文件访问未授权，先在「设置 → 文件访问」里授权"
    }

    /** [onProgress]：已处理的所选张数与总数。[from] 是入口，供统计用；分批调用的自己汇总，不传 */
    suspend fun quarantinePictures(
        ids: Collection<Long>, options: PictureDeleteOptions, reason: String, scope: QqSourceScope? = null,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }, from: String? = null,
    ): PictureDeleteResult {
        val started = System.nanoTime()
        return performPictures(ids,options,reason,scope,permanent=false,onProgress).also { track(from, false, ids.size, it, started) }
    }

    suspend fun deletePicturesPermanently(
        ids: Collection<Long>, options: PictureDeleteOptions, scope: QqSourceScope? = null,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }, from: String? = null,
    ): PictureDeleteResult {
        val started = System.nanoTime()
        return performPictures(ids,options,"",scope,permanent=true,onProgress).also { track(from, true, ids.size, it, started) }
    }

    private fun track(from: String?, permanent: Boolean, count: Int, result: PictureDeleteResult, started: Long) {
        if (from == null || count == 0) return
        analytics?.deleted(from, permanent, count, result.selectedProcessed, result.skipped, result.partial, result.bytes, elapsedMs(started))
    }

    /** 按规划器的分块整批处理 */
    private suspend fun performPictures(
        ids: Collection<Long>, options: PictureDeleteOptions, reason: String, scope: QqSourceScope?, permanent: Boolean,
        onProgress: (done: Int, total: Int) -> Unit,
    ): PictureDeleteResult = statsCache.holding {
        withContext(Dispatchers.IO) {
            val started = System.currentTimeMillis()
            val provider=accessManager.current()
            if(!provider.isAvailable())return@withContext PictureDeleteResult(skipped=ids.size)
            val mode=provider.getAccessMode()
            val bound=fileOpsClient.bind(mode)?:return@withContext PictureDeleteResult(skipped=ids.size)
            var result=PictureDeleteResult()
            val total=ids.size
            var done=0
            val timer=StepTimer()
            try {
                onProgress(0,total)
                timer.measure("reconcile") { reconcilePendingWithProvider(provider) }
                val renames=renameStates.getOrPut(mode) { LinkedPictureOperations.RenameState() }
                if(!renames.prepared) {
                    // Root 先去掉回收站目录的配额标记，之后可以直接改名移入
                    renames.prepared=true
                    val prepared=runCatching { bound.callWithTimeout { it.allowRenameInto(rootDir.path) } }.getOrDefault(-1)
                    if(prepared!=0)Timber.i("Trash renames prepared: %d",prepared)
                }
                val operations=linkedOperations(bound,timer,renames)
                val expiry=computeExpiry()
                PictureFamilyPlanner(db,settings.chatpicPath.first(),timer).batches(ids,options,bound,scope) { groups ->
                    val open=groups.filter { it.blocked==null }
                    result+=PictureDeleteResult(skipped=groups.size-open.size)
                    if(open.isNotEmpty())result+=if(permanent)operations.permanentlyDeleteAll(open,options.includeArchived)
                        else operations.quarantineAll(open,reason,expiry,options.includeArchived)
                    done+=groups.sumOf { it.selectedIds.size }
                    onProgress(done.coerceAtMost(total),total)
                }
                result
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) { Timber.w(e,"Picture delete stopped");result.copy(partial=result.partial+1) }
            finally {
                bound.close()
                // 放回原处的归档图按设置重新隐藏
                if(options.includeArchived)runCatching { archive.sync() }
                onProgress(total,total)
                Timber.i("Pictures %s: %d selected, %d files in %d ms (%s)", if(permanent)"deleted" else "trashed", total, result.files,
                    System.currentTimeMillis()-started, timer)
            }
        }
    }

    internal fun linkedOperations(
        bound: BoundFileOps, timer: StepTimer = StepTimer(),
        renames: LinkedPictureOperations.RenameState = LinkedPictureOperations.RenameState(),
    ): LinkedPictureOperations = LinkedPictureOperations(
        db,bound,rootDir,inFlight,
        thumbnail={ image -> generateThumbnail(bound,image) },
        timer=timer,
        renames=renames,
    )

    /** 各访问方式下改名能不能移进回收站 */
    private val renameStates = ConcurrentHashMap<com.xjw.qalbum.domain.model.AccessMode, LinkedPictureOperations.RenameState>()

    /** 批量移入回收站：先写日志并再次核对归档，再移动文件，失败的恢复原状态 */
    suspend fun quarantineBatch(
        items: List<Pair<Long, String>>,
        options: PictureDeleteOptions = PictureDeleteOptions(),
    ): Int = quarantinePictures(items.map { it.first },options,items.firstOrNull()?.second.orEmpty()).selectedProcessed

    /** [restored] 恢复的图片，[groups] 恢复的组，[occupied] 原位置已有文件、没有恢复的组 */
    data class RestoreReport(
        val restored: List<Long> = emptyList(),
        val groups: List<Long> = emptyList(),
        val occupied: List<Long> = emptyList(),
    )

    /**
     * 批量恢复，每组一条 [quarantineIds]。原位置已有文件的组默认不动，[keepExisting] 时保留现有的文件。
     * 每 [RESTORE_PAGE] 组一批，两批同时进行
     */
    suspend fun restoreAll(
        quarantineIds: List<Long>, keepExisting: Boolean = false, onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): RestoreReport = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val restored = ArrayList<Long>()
        val groups = ArrayList<Long>()
        val occupied = ArrayList<Long>()
        val adopted = ArrayList<Long>()
        val provider = accessManager.current()
        if (!provider.isAvailable()) return@withContext RestoreReport()
        val bound = fileOpsClient.bind(provider.getAccessMode()) ?: return@withContext RestoreReport()
        try {
            val operations = linkedOperations(bound)
            val done = AtomicInteger(0)
            val lock = Any()
            val permits = Semaphore(RESTORE_PARALLEL)
            suspend fun restorePage(page: List<Long>) {
                val heads = cleanupDao.getQuarantineByIds(page).associateBy { it.id }
                val members = heads.values.mapNotNull { it.groupId }.distinct().chunked(SQL_CHUNK)
                    .flatMap { cleanupDao.getQuarantineGroups(it) }.groupBy { it.groupId }
                val grouped = page.mapNotNull { heads[it] }.distinctBy { it.groupId }
                val results = operations.restoreGroups(grouped.map { members[it.groupId].orEmpty() }, keepExisting)
                synchronized(lock) {
                    grouped.forEachIndexed { k, head ->
                        when (results[k].outcome) {
                            RestoreOutcome.RESTORED -> {
                                restored += members[head.groupId].orEmpty().map { it.imageId }
                                groups += head.id
                                adopted += results[k].archive
                            }
                            RestoreOutcome.OCCUPIED -> occupied += head.id
                            RestoreOutcome.FAILED -> Unit
                        }
                    }
                }
                onProgress(done.addAndGet(page.size).coerceAtMost(quarantineIds.size), quarantineIds.size)
            }
            var rest = quarantineIds
            while (rest.isNotEmpty()) {
                coroutineScope {
                    rest.chunked(RESTORE_PAGE).map { page -> async { permits.withPermit { restorePage(page) } } }.awaitAll()
                }
                // 剩下的是同一张图的另几份，一轮只处理一份
                rest = if (keepExisting) occupied.toList().also { occupied.clear() } else emptyList()
            }
        } finally {
            bound.close()
            // 接替归档旧记录的新图也归档
            if (adopted.isNotEmpty()) runCatching { archive.archive(adopted) }
            if (restored.isNotEmpty()) runCatching { archive.sync() }
            Timber.i("Pictures restored: %d of %d groups (%d occupied) in %d ms", groups.size, quarantineIds.size, occupied.size,
                System.currentTimeMillis() - started)
        }
        RestoreReport(restored, groups, occupied)
    }

    /** 永久删除回收站记录，[records] 每组一行；文件没删掉的记录留着，下次再试。返回整组清除的组数 */
    suspend fun purgeByRecords(records: List<QuarantineEntity>): Int = withContext(Dispatchers.IO) {
        val groups=records.mapNotNull { it.groupId }.distinct().chunked(SQL_CHUNK)
            .flatMap { cleanupDao.getQuarantineGroups(it) }.groupBy { it.groupId }.values
        val purged=purgeFiles(groups.flatten()).mapTo(HashSet()) { it.id }
        groups.count { group->group.all { it.id in purged } }
    }

    private suspend fun purgeFiles(records: List<QuarantineEntity>): List<QuarantineEntity> = withContext(Dispatchers.IO) {
        if (records.isEmpty()) return@withContext emptyList()
        val purged = ArrayList<QuarantineEntity>(records.size)
        // 正在操作的图这次跳过
        val claimed = records.filter { it.state == STATE_READY && inFlight.add(it.imageId) }
        try {
            val leftover = ArrayList<Pair<QuarantineEntity, File>>()
            for (r in claimed) {
                val file = File(r.quarantinePath)
                if (file.exists() && file.delete()) purged.add(r) else leftover.add(r to file)
            }
            // 应用删不掉的交给特权进程，本就不存在的也算已删除
            if (leftover.isNotEmpty()) {
                val gone = deleteLeftovers(leftover.map { it.second.absolutePath })
                leftover.forEachIndexed { i, (r, file) ->
                    if (gone[i]) purged.add(r) else Timber.w("PurgeByRecords: delete failed, keep record ${r.id} (${file.absolutePath})")
                }
            }
            purged.forEach { r -> r.thumbnailPath?.let { runCatching { File(it).delete() } } }
            if (purged.isNotEmpty()) {
                withContext(NonCancellable) {
                    db.withTransaction {
                        // 只标记还在回收站的行，期间被恢复的不能标成已删除
                        val now = System.currentTimeMillis()
                        purged.map { it.imageId }.chunked(SQL_CHUNK).forEach { imageDao.markDeletedFromStatus(it, now, "quarantined") }
                        purged.map { it.id }.chunked(SQL_CHUNK).forEach { cleanupDao.deleteQuarantineByIds(it) }
                    }
                }
            }
        } finally {
            claimed.forEach { inFlight.remove(it.imageId) }
        }
        Timber.i("PurgeByRecords: purged ${purged.size}/${records.size}")
        purged
    }

    /** 服务连不上时都算没删掉，下次再清 */
    private suspend fun deleteLeftovers(paths: List<String>): List<Boolean> {
        val provider = accessManager.current()
        val bound = (if (provider.isAvailable()) fileOpsClient.bind(provider.getAccessMode()) else null)
            ?: return List(paths.size) { false }
        return try {
            paths.chunked(PATH_CHUNK).flatMap { page -> bound.callWithTimeout { it.deleteFiles(page.toTypedArray()) }.toList() }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.w(t, "PurgeByRecords: batch delete failed")
            List(paths.size) { false }
        } finally {
            bound.close()
        }
    }

    /** 清理到期的记录，由 QuarantinePurgeWorker 每天执行 */
    suspend fun purgeExpired(): Int = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        var purged = 0
        var afterId = 0L
        while (true) {
            ensureActive()
            val page = cleanupDao.listExpiredQuarantinePaged(now, afterId, EXPIRE_PAGE)
            if (page.isEmpty()) break
            afterId = page.last().id
            purged += purgeByRecords(page)
        }
        if (purged > 0) Timber.i("QuarantineManager: purged $purged expired records")
        purged
    }

    /** 处理上次退出时没完成的移动，返回处理的张数 */
    suspend fun reconcilePending(): Int = withContext(Dispatchers.IO) {
        val provider = accessManager.current()
        if (provider.isAvailable()) reconcilePendingWithProvider(provider) else 0
    }

    private suspend fun reconcilePendingWithProvider(provider: FileAccessProvider): Int {
        var afterId = 0L
        var reconciled = 0
        // 同组记录只处理一次
        val groups = HashSet<String?>()
        while (true) {
            currentCoroutineContext().ensureActive()
            val page = cleanupDao.listPendingQuarantinePaged(afterId, RECONCILE_PAGE)
            if (page.isEmpty()) return reconciled
            afterId = page.last().id
            for (record in page.filter { groups.add(it.groupId) }) {
                val bound = fileOpsClient.bind(provider.getAccessMode()) ?: return reconciled
                try { reconciled += linkedOperations(bound).reconcileByRecord(record) }
                finally { bound.close() }
            }
        }
    }

    /** 缩略图：降采样到 480 px 以内并转正，本身很小的图原样保存，超过 [THUMB_SOURCE_MAX] 的跳过 */
    private suspend fun generateThumbnail(bound: BoundFileOps, image: ImageEntity): String? {
        if (image.size > THUMB_SOURCE_MAX) return null
        return try {
            val source = bound.callWithTimeout(onAbandoned = { it?.close() }) { it.openRead(image.path) } ?: return null
            val bytes = ParcelFileDescriptor.AutoCloseInputStream(source).use { it.readUpTo(THUMB_SOURCE_MAX) } ?: return null
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (opts.outWidth <= 0) return null
            val dest = File(thumbDir, "${image.id}.jpg")
            // 小图原样保存，省去解码与重新压缩
            if (bytes.size <= THUMB_COPY_MAX_BYTES && maxOf(opts.outWidth, opts.outHeight) <= THUMB_COPY_MAX_PX) {
                dest.writeBytes(bytes)
                return dest.absolutePath
            }
            var sample = 1
            var w = opts.outWidth
            var h = opts.outHeight
            while (w > 480 || h > 480) {
                sample *= 2
                w /= 2; h /= 2
            }
            val opts2 = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts2) ?: return null
            val bitmap = applyExifOrientation(bytes, decoded)
            dest.outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 70, out) }
            bitmap.recycle()
            dest.absolutePath
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.w(t, "Thumbnail generation failed for ${image.path}")
            null
        }
    }

    /** 重新编码的 JPEG 不带方向，先按 EXIF 转正 */
    private fun applyExifOrientation(source: ByteArray, bitmap: Bitmap): Bitmap {
        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(source))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f); matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f); matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }
        val rotated = runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrNull() ?: return bitmap
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }

    private suspend fun computeExpiry(): Long {
        val retentionDays = settings.quarantineRetentionDays.first()
        return System.currentTimeMillis() + retentionDays * ONE_DAY_MS
    }

    companion object {
        private const val ONE_DAY_MS = 86_400_000L

        /** 不超过旧版 SQLite 的变量上限（999） */
        private const val SQL_CHUNK = 900
        private const val PATH_CHUNK = 200

        private const val EXPIRE_PAGE = 200

        private const val RECONCILE_PAGE = 200

        private const val RESTORE_PAGE = 100

        /** 一批移动文件时另一批写数据库 */
        private const val RESTORE_PARALLEL = 2

        private const val STATE_READY = "ready"

        /** 源文件超过这个大小就不生成缩略图 */
        private const val THUMB_SOURCE_MAX = 32 * 1024 * 1024

        /** 不超过这个大小与边长的原样保存 */
        private const val THUMB_COPY_MAX_BYTES = 160 * 1024
        private const val THUMB_COPY_MAX_PX = 640
    }
}

/** 最多读 [maxBytes] 字节，没有内容时为 null */
private fun InputStream.readUpTo(maxBytes: Int): ByteArray? {
    val buffer = ByteArray(64 * 1024)
    val out = java.io.ByteArrayOutputStream(64 * 1024)
    var total = 0
    while (total < maxBytes) {
        val read = read(buffer)
        if (read == -1) break
        val toWrite = minOf(read, maxBytes - total)
        out.write(buffer, 0, toWrite)
        total += toWrite
    }
    return if (total == 0) null else out.toByteArray()
}
