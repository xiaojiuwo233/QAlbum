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
 * 回收站
 *
 * 删除操作的实际语义：把文件从 chatpic 移动到 App 专属目录 `<externalFilesDir>/quarantine/`
 * （可恢复，默认 30 天后由 [purgeExpired]/QuarantinePurgeWorker 真正删除，
 * 见 [SettingsRepository.quarantineRetentionDays]）。
 *
 * 目录选择：外部专属目录不吃 /data 配额（回收站可达数十 GB），卸载/清除数据行为与 filesDir
 * 一致。
 *
 * 批量移入走 [quarantineBatch]：分组「先写 pending 日志 → 移文件
 * → 原子 finalize」。进程死亡后 [reconcilePending] 根据源/目标存在性继续完成或回滚；块内
 * 文件走批量通道（moveFiles / deleteFiles / AIDL fd 直读），不逐张派生 shell 进程。
 *
 * 缩略图必须由 App 自己生成写入（[thumbDir]）：root 特权 move 进来的原图属 root、App 进程读不了，
 * 不能直接拿移动后的原图展示，故回收站列表/预览都用 App 写的缩略图。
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
    /** 删除期间暂停清理页的统计重算（见 StatsCache.hold），数据库先给删除用 */
    private val statsCache: StatsCache? = null,
    private val analytics: Analytics? = null,
) {

    /** 回收站根目录（外部专属目录；存储不可用时回退 filesDir） */
    private val rootDir: File by lazy {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        File(base, "quarantine").apply { if (!exists()) mkdirs() }
    }

    /** 缩略图目录（App 自己写入，保证 App 可读，用于回收站展示） */
    private val thumbDir: File by lazy {
        File(rootDir, "thumb").apply { if (!exists()) mkdirs() }
    }

    /**
     * 正在被移入/恢复/清除的 imageId。同一图的两次操作指向同一 dest 文件，重入会把先前
     * 成功隔离的真实文件当「半截文件」清掉（物理销毁可恢复照片），故后到者直接跳过。
     */
    private val inFlight: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    /**
     * 删除确认弹窗用的事实（只查库，不碰文件，选得再多也很快）：会删掉的大小（自身的、连同其他版本的）、
     * 有其他版本的张数、归档（受保护）的张数、其他聊天也在用的张数，以及文件访问是否就绪。
     * 「共用」与执行时的判断一致：不限范围时出现在不止一个会话 / 发送人里，限定来源时出现在范围之外。
     * 实际删除时仍逐组核对文件与关联（见 [PictureFamilyPlanner]）。[includeArchived] 为归档页删除：归档不算保护。
     */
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
     * 确认弹窗里的「共用」能不能按来源统计的投影（qq_image_contexts，每张图在每个会话 / 发送人组合里一行）判断：能时返回
     * [scope] 对应的分类 id（不限范围或没给键的为 null），不能时返回 null、逐条消息核对。逐条核对要把所选图片关联的消息全读
     * 一遍，选中几百张热门表情就是几十万条，期间弹窗的按钮一直点不了。
     *
     * 投影与关联一致才能用：没在等整体重建（没标脏）、没有读取进行到一半（新读到的关联要到读取结束才投影，期间读取位置
     * 还留着）、范围的分类已经建好。
     */
    private suspend fun projectedScope(scope: QqSourceScope?): QqScopeIds? {
        val sources = db.qqSourceDao()
        if (sources.cacheDirty() || settings.qqReadBaseline.first() != null) return null
        val conversation = scope?.groupKey?.let { sources.facetId(0, it) ?: return null }
        val sender = scope?.senderKey?.let { sources.facetId(1, it) ?: return null }
        return QqScopeIds(conversation, sender)
    }

    /** 文件访问是否就绪：未就绪时返回可读原因（大量选择时删除弹窗用它代替逐个核对） */
    suspend fun fileAccessError(): String? = withContext(Dispatchers.IO) {
        if (accessManager.current().isAvailable()) null else "文件访问未授权，先在「设置 → 文件访问」里授权"
    }

    /**
     * [onProgress]（已处理的所选张数, 总数）每批回调一次，供 UI 显示进度。
     * [from] 是从哪里删的（统计用，见 Analytics.deleted）；分批调用的（规则、按来源清理）自己汇总后再记，不传。
     */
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

    /** 按规划器的分块（约 200 张一批）整批处理：每批只有几个事务和几次 binder 调用，不逐组提交 */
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
                    // Root：去掉回收站目录的配额继承标记，之后移入回收站都是改名，不用复制（见 FileOpsImpl.allowRenameInto）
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
                // 归档页删除：放回原处（核验失败回滚）的归档图按设置重新隐藏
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

    /** 各访问方式下改名能不能移进回收站（Root 先去掉目录的配额标记；Shizuku 确认移不进后直接复制） */
    private val renameStates = ConcurrentHashMap<com.xjw.qalbum.domain.model.AccessMode, LinkedPictureOperations.RenameState>()

    /**
     * 批量移入回收站。每块先持久化 pending 日志并在同一事务重验归档，再处理文件。
     * 文件成功后把日志转 ready、图片转 quarantined；失败项恢复 active。任何崩溃点都有日志可对账。
     */
    suspend fun quarantineBatch(
        items: List<Pair<Long, String>>,
        options: PictureDeleteOptions = PictureDeleteOptions(),
    ): Int = quarantinePictures(items.map { it.first },options,items.firstOrNull()?.second.orEmpty()).selectedProcessed

    /**
     * 批量恢复的结果：恢复了的组里全部图片的 id、恢复了的组（回收站记录 id，每组一条）、原位置已经有文件没有恢复的组
     * （回收站记录 id）
     */
    data class RestoreReport(
        val restored: List<Long> = emptyList(),
        val groups: List<Long> = emptyList(),
        val occupied: List<Long> = emptyList(),
    )

    /**
     * 批量恢复（[quarantineIds] 每组一条，整组恢复）。原位置已经有文件（多是 QQ 又下载了一份）的组默认不动、记在
     * [RestoreReport.occupied] 里；[keepExisting] 时用现有的文件，其余照常送回。每 [RESTORE_PAGE] 组一批整批处理
     * （见 LinkedPictureOperations.restoreGroups），两批同时进行：一批在特权进程里移动文件时，另一批写数据库；
     * 归档最后同步一次。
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
                // 用现有的文件时还剩下的，是同一张图的另几份（一轮只处理一份），接着处理
                rest = if (keepExisting) occupied.toList().also { occupied.clear() } else emptyList()
            }
        } finally {
            bound.close()
            // 接替了归档过的旧记录的新图接着归档
            if (adopted.isNotEmpty()) runCatching { archive.archive(adopted) }
            if (restored.isNotEmpty()) runCatching { archive.sync() }
            Timber.i("Pictures restored: %d of %d groups (%d occupied) in %d ms", groups.size, quarantineIds.size, occupied.size,
                System.currentTimeMillis() - started)
        }
        RestoreReport(restored, groups, occupied)
    }

    /**
     * 批量永久删除回收站记录：删私有目录文件（File API，无需特权；删不掉的再交给特权进程一次批删）+
     * 同一事务批量标记 deleted、批量删 quarantine 行。文件没删掉的记录留着，下次清理重试。[records] 每组一行
     * 代表记录，调用方按页（200 组左右）传入；返回整组清除的组数。
     */
    suspend fun purgeByRecords(records: List<QuarantineEntity>): Int = withContext(Dispatchers.IO) {
        val groups=records.mapNotNull { it.groupId }.distinct().chunked(SQL_CHUNK)
            .flatMap { cleanupDao.getQuarantineGroups(it) }.groupBy { it.groupId }.values
        val purged=purgeFiles(groups.flatten()).mapTo(HashSet()) { it.id }
        groups.count { group->group.all { it.id in purged } }
    }

    private suspend fun purgeFiles(records: List<QuarantineEntity>): List<QuarantineEntity> = withContext(Dispatchers.IO) {
        if (records.isEmpty()) return@withContext emptyList()
        val purged = ArrayList<QuarantineEntity>(records.size)
        // 与 restore/quarantine 互斥：正被操作的图本页跳过（keyset afterId 推进，不会死循环）
        val claimed = records.filter { it.state == STATE_READY && inFlight.add(it.imageId) }
        try {
            val leftover = ArrayList<Pair<QuarantineEntity, File>>()
            for (r in claimed) {
                val file = File(r.quarantinePath)
                if (file.exists() && file.delete()) purged.add(r) else leftover.add(r to file)
            }
            // App 看不到或删不掉的文件（特权进程移入的）：一次批删，「本就不存在」也算删除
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
                        // 守卫 from='quarantined'：逐页清空期间被用户恢复成 active 的行，
                        // 不会被拿着旧页快照的 purge 误标 deleted（status='deleted' 是纯净统计源）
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

    /** 特权批删（已删或本就不存在 = true）；服务连不上时都算没删掉，下次再清 */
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

    /**
     * 清理已过期（expires_at ≤ now）的回收站记录，让 UI 承诺的「N 天后自动删除」真实生效。
     * keyset 逐页取出走 [purgeByRecords]；删失败被保留的记录 id ≤ afterId，不会原地打转。
     * 由 [com.xjw.qalbum.worker.QuarantinePurgeWorker] 每日调度。
     */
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

    /** 对账上次进程退出时留下的文件操作日志（见 [LinkedPictureOperations.reconcileByRecord]），返回收尾了几张 */
    suspend fun reconcilePending(): Int = withContext(Dispatchers.IO) {
        val provider = accessManager.current()
        if (provider.isAvailable()) reconcilePendingWithProvider(provider) else 0
    }

    private suspend fun reconcilePendingWithProvider(provider: FileAccessProvider): Int {
        var afterId = 0L
        var reconciled = 0
        // 同组记录按组整体对账，一组只处理一次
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

    /**
     * 缩略图生成：读源图（fd 直读优先，带上限；批量移入时每组只取最小的可用版本）→ 降采样解码到 ≤480px →
     * 按 EXIF Orientation 校正 → JPEG 压缩写入 App 私有 [thumbDir]（App 可读）；本身就很小的图原样存下。
     * 超过 [THUMB_SOURCE_MAX] 的超大图直接跳过，避免整读进内存的瞬时堆压力。
     */
    private suspend fun generateThumbnail(bound: BoundFileOps, image: ImageEntity): String? {
        if (image.size > THUMB_SOURCE_MAX) return null
        return try {
            val source = bound.callWithTimeout(onAbandoned = { it?.close() }) { it.openRead(image.path) } ?: return null
            val bytes = ParcelFileDescriptor.AutoCloseInputStream(source).use { it.readUpTo(THUMB_SOURCE_MAX) } ?: return null
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (opts.outWidth <= 0) return null
            val dest = File(thumbDir, "${image.id}.jpg")
            // 本身就是小图（QQ 的缩略图）：原样存下，显示时图片加载器会按 EXIF 方向解码，省掉一次解码和重新压缩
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

    /**
     * 按原图 EXIF Orientation 旋转/翻转像素：重编码后的 JPEG 不携带方向 tag，不校正则竖拍照片横躺。
     * 用框架 ExifInterface（InputStream 构造 API 24+，minSdk 26 满足），不为此引入 androidx 依赖。
     */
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

        /** IN 查询分块（低版本系统 SQLite 变量上限 999） */
        private const val SQL_CHUNK = 900
        private const val PATH_CHUNK = 200

        /** 过期清理逐页大小。 */
        private const val EXPIRE_PAGE = 200

        private const val RECONCILE_PAGE = 200

        /** 批量恢复每批的组数 */
        private const val RESTORE_PAGE = 100

        /** 同时进行的恢复批数：一批移动文件（特权进程）时另一批写数据库，两边错开 */
        private const val RESTORE_PARALLEL = 2

        private const val STATE_READY = "ready"

        /** 缩略图源文件读取上限：超过则跳过缩略图。 */
        private const val THUMB_SOURCE_MAX = 32 * 1024 * 1024

        /** 不超过这个大小与边长的源图直接当缩略图存下 */
        private const val THUMB_COPY_MAX_BYTES = 160 * 1024
        private const val THUMB_COPY_MAX_PX = 640
    }
}

/** 读流至多 [maxBytes] 字节；空内容返回 null。 */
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
