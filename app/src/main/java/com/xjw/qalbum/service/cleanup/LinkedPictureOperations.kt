package com.xjw.qalbum.service.cleanup

import androidx.room.withTransaction
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.data.db.entity.QuarantineEntity
import com.xjw.qalbum.fileops.BinderCallTimeoutException
import com.xjw.qalbum.fileops.BoundFileOps
import com.xjw.qalbum.fileops.IFileOps
import com.xjw.qalbum.qq.QqCachePaths
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.ErrnoException
import android.system.OsConstants
import java.io.FileOutputStream
import com.xjw.qalbum.fileops.HeaderBatchCodec
import com.xjw.qalbum.service.indexer.MagicBytesDetector
import java.io.IOException
import kotlinx.coroutines.CancellationException
import timber.log.Timber

/** 文件组的移入回收站、永久删除与恢复，改动原位置前都要核对文件没有变过 */
internal class LinkedPictureOperations(
    private val db: AppDatabase,
    private val bound: BoundFileOps,
    private val directory: File,
    private val inFlight: MutableSet<Long>,
    private val thumbnail: suspend (ImageEntity) -> String?,
    private val timer: StepTimer = StepTimer(),
    private val renames: RenameState = RenameState(),
) {
    /** 改名能不能移进回收站目录；同一访问方式下记住结果，移不进的直接复制 */
    class RenameState {
        @Volatile var refused = false
        @Volatile var prepared = false
    }

    private val images = db.imageDao()
    private val cleanup = db.cleanupDao()
    private data class State(val size: Long, val mtime: Long, val stamp: String)

    /** 批量处理中的一组：图片行、回收站记录、缩略图与结果 */
    private class Item(val group: PictureFileGroup, val rows: List<ImageEntity>) {
        var records: List<QuarantineEntity> = emptyList()
        var thumbnail: String? = null
        var settled = false
        var result = skipped(group.blocked ?: SkipReason.CHANGED)

        fun skipped(reason: SkipReason) = PictureDeleteResult.skipped(reason, group.selectedIds.size)
    }

    /** [archived] 为真时归档的图也可移入 */
    suspend fun quarantineAll(groups: List<PictureFileGroup>, reason: String, expiresAt: Long, archived: Boolean = false): PictureDeleteResult =
        isolate(groups, reason, expiresAt, thumbnails = true, archived = archived).sum()

    /**
     * 整批移入回收站：登记、写日志、移动、落定各做一次批量操作，中断后按组对账。
     * [then] 在这些组仍被占用时接着处理，永久删除用
     */
    private suspend fun isolate(groups: List<PictureFileGroup>, reason: String, expiresAt: Long, thumbnails: Boolean, archived: Boolean,
        then: suspend (List<Item>) -> Unit = {}): List<Item> {
        val items = timer.measure("register") { register(groups) }
        val claimed = items.filter { it.rows.isNotEmpty() && it.rows.size == it.group.assets.size && inFlight.claim(it.rows.map { r -> r.id }) }
        try {
            val logged = timer.measure("log") { db.withTransaction {
                val current = claimed.flatMap { it.rows }.map { it.id }.chunked(SQL_CHUNK).flatMap { images.getLinkedCleanupEligible(it, archived) }.associateBy { it.id }
                val now = System.currentTimeMillis()
                val drafts = ArrayList<QuarantineEntity>()
                val owners = ArrayList<Item>()
                for (item in claimed) {
                    val rows = item.rows.mapNotNull { current[it.id] }
                    if (rows.size != item.rows.size || rows.any { r -> item.group.assets.none { it.path == r.path && it.size == r.size && it.mtime == r.mtime } }) continue
                    val token = UUID.randomUUID().toString()
                    for (image in rows) {
                        drafts += QuarantineEntity(imageId = image.id, originalPath = image.path, quarantinePath = File(directory, "${token}_${image.id}_${image.filename}").path,
                            thumbnailPath = null, reason = reason, size = image.size, quarantinedAt = now, expiresAt = expiresAt,
                            state = "pending", groupId = token, fileCount = rows.size, sourceStamp = item.group.assets.first { it.path == image.path }.stamp)
                        owners += item
                    }
                }
                val ids = cleanup.insertQuarantineAll(drafts)
                check(drafts.map { it.imageId }.chunked(SQL_CHUNK).sumOf { images.markLinkedQuarantinePending(it, archived) } == drafts.size)
                drafts.indices.groupBy({ owners[it] }, { drafts[it].copy(id = ids[it]) })
            } }
            for ((item, records) in logged) item.records = records
            val open = items.filter { it.records.isNotEmpty() }
            if (open.isEmpty()) return items
            directory.mkdirs()
            if (thumbnails) timer.measure("thumbs") { makeThumbnails(open) }
            val records = open.flatMap { it.records }
            // 已知改名移不进来就直接复制
            val tryRename = !renames.refused
            val direct = if (tryRename) timer.measure("move") { move(records.map { it.originalPath }, records.map { it.quarantinePath }, records.map { it.sourceStamp!! }) }
                else List(records.size) { false }
            if (tryRename && records.size >= RENAME_PROBE && direct.none { it }) {
                renames.refused = true
                Timber.i("Trash renames refused, copying from now on")
            }
            val refused = records.filterIndexed { i, _ -> !direct[i] }
            val mtimes = open.flatMap { it.group.assets }.associate { it.path to it.mtime }
            val problems = if (refused.isEmpty()) emptyMap() else timer.measure("copy") { copyAll(refused, mtimes) }
            val complete = open.filter { it.records.first().groupId !in problems }
            if (complete.isNotEmpty()) timer.measure("finalize") { withContext(NonCancellable) { db.withTransaction {
                val ids = complete.flatMap { it.records }.map { it.imageId }
                check(ids.chunked(SQL_CHUNK).sumOf { images.finalizeQuarantine(it) } == ids.size)
                for (item in complete) for (r in item.records) cleanup.markQuarantineReady(r.id, item.thumbnail)
            } } }
            for (item in complete) {
                item.settled = true
                item.records = item.records.map { it.copy(state = "ready", thumbnailPath = item.thumbnail) }
                item.result = PictureDeleteResult(pictures = 1, files = item.records.size, selectedProcessed = item.group.selectedIds.size, bytes = item.records.sumOf { it.size })
            }
            for (item in open) if (!item.settled) {
                val outcome = withContext(NonCancellable) { settle(item) }
                item.result = if (outcome > 0) PictureDeleteResult(files = outcome, partial = 1) else item.skipped(problems.getValue(item.records.first().groupId))
            }
            then(complete)
            return items
        } catch (e: BinderCallTimeoutException) {
            // 特权进程可能还在动这些文件，此时的状态不作数，留给下次对账
            for (item in items) item.settled = true
            throw e
        } finally {
            withContext(NonCancellable) {
                for (item in items) if (item.records.isNotEmpty() && !item.settled) {
                    val pending = cleanup.getQuarantineById(item.records.first().id)
                    if (pending?.state == "pending") runCatching { settle(item) }
                }
            }
            for (item in claimed) release(item.rows.map { it.id })
        }
    }

    /** 按日志对账：留在回收站的补上缩略图，整组回滚的删掉缩略图 */
    private suspend fun settle(item: Item): Int {
        val outcome = reconcile(item.records.map { it.copy(thumbnailPath = item.thumbnail) })
        item.settled = true
        val thumb = item.thumbnail
        if (thumb != null && cleanup.getQuarantineGroup(item.records.first().groupId!!).isEmpty()) runCatching { File(thumb).delete() }
        return outcome
    }

    /** 每组一张缩略图，用最小的可用版本生成 */
    private suspend fun makeThumbnails(items: List<Item>) = coroutineScope {
        val permits = Semaphore(PARALLELISM)
        items.map { item -> async(background) {
            permits.withPermit { item.thumbnail = item.rows.sortedBy { thumbnailRank(it) }.firstNotNullOfOrNull { thumbnail(it) } }
        } }.awaitAll()
    }

    private fun thumbnailRank(image: ImageEntity): Int = when {
        image.sourceType == "chatthumb" && QqCachePaths.stripAlias(image.path).endsWith("_hd") -> 0
        image.sourceType == "chatimg" -> 1
        image.sourceType == "chatthumb" -> 2
        else -> 3
    }

    private fun List<Item>.sum(): PictureDeleteResult = fold(PictureDeleteResult()) { total, item -> total + item.result }

    /**
     * 改名移不进的改为复制，返回没移走的组与原因。复制要先占一份空间，所以分批进行，每批复制完就删原文件；
     * 组里有一个没复制好，整组的原文件都不动，免得几个版本分在两处
     */
    private suspend fun copyAll(records: List<QuarantineEntity>, mtimes: Map<String, Long>): Map<String?, SkipReason> {
        val problems = HashMap<String?, SkipReason>()
        val waiting = ArrayDeque(records.groupBy { it.groupId }.values)
        while (waiting.isNotEmpty()) {
            val room = directory.usableSpace / 4 * 3
            val batch = ArrayList(waiting.removeFirst())
            var bytes = batch.sumOf { it.size }
            if (bytes > room) {
                problems[batch.first().groupId] = SkipReason.NO_SPACE
                continue
            }
            while (waiting.isNotEmpty()) {
                bytes += waiting.first().sumOf { it.size }
                if (bytes > minOf(room, COPY_BATCH_BYTES)) break
                batch += waiting.removeFirst()
            }
            val copied = chunks(batch.size, 1, background) { page -> page.map { copyOne(batch[it], mtimes[batch[it].originalPath]) } }
            batch.zip(copied) { record, problem -> if (problem != null) problems[record.groupId] = problem }
            // 复制期间原文件变了的，副本作废
            batch.zip(states(batch.map { it.originalPath })) { record, now -> if (now?.stamp != record.sourceStamp) problems[record.groupId] = SkipReason.CHANGED }
            val (kept, whole) = batch.partition { it.groupId in problems }
            kept.forEach { runCatching { File(it.quarantinePath).delete() } }
            whole.zip(delete(whole.map { it.originalPath }, whole.map { it.sourceStamp!! })) { record, gone -> if (!gone) problems[record.groupId] = SkipReason.DENIED }
        }
        return problems
    }

    /** 复制一个文件到回收站，成功时为 null，否则删掉副本并返回原因 */
    private suspend fun copyOne(record: QuarantineEntity, mtime: Long?): SkipReason? {
        val dest = File(record.quarantinePath)
        var created = false
        try {
            val input = bound.callWithTimeout(onAbandoned = { it?.close() }) { it.openRead(record.originalPath) } ?: return SkipReason.DENIED
            ParcelFileDescriptor.AutoCloseInputStream(input).use { stream ->
                // 不能把 Os.open 的描述符包成输出流：关流时不会关掉它，删掉的文件会一直占着空间
                if (!dest.createNewFile()) return SkipReason.FAILED
                created = true
                FileOutputStream(dest).use { out ->
                    // 优先在内核里复制，不支持时接着普通读写
                    val channel = stream.channel
                    var position = 0L
                    val size = channel.size()
                    try {
                        while (position < size) {
                            val sent = channel.transferTo(position, size - position, out.channel)
                            if (sent <= 0) break
                            position += sent
                        }
                    } catch (_: IOException) {}
                    if (position < size) { channel.position(position);stream.copyTo(out, COPY_BUFFER) }
                    out.fd.sync()
                }
            }
            if (dest.length() != record.size) return SkipReason.CHANGED
            mtime?.let { dest.setLastModified(it) }
            created = false
            return null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Trash copy failed: %s", record.originalPath)
            return if ((e.cause as? ErrnoException)?.errno == OsConstants.ENOSPC) SkipReason.NO_SPACE else SkipReason.FAILED
        } finally {
            if (created) runCatching { dest.delete() }
        }
    }

    /** 永久删除也先移入回收站再删，中途退出不会丢失原位置 */
    suspend fun permanentlyDeleteAll(groups: List<PictureFileGroup>, archived: Boolean = false): PictureDeleteResult =
        isolate(groups, "用户永久删除", Long.MAX_VALUE, thumbnails = false, archived = archived) { ready ->
        if (ready.isNotEmpty()) withContext(NonCancellable) {
            val records = ready.flatMap { it.records }
            val info = states(records.map { it.quarantinePath }).let { list -> records.indices.associate { records[it].id to list[it] } }
            // 组里有文件对不上，就整组留在回收站
            val targets = ready.filter { item -> item.records.all { info[it.id]?.size == it.size } }.flatMap { it.records }
            val result = delete(targets.map { it.quarantinePath }, targets.map { info.getValue(it.id)!!.stamp })
            val done = targets.filterIndexed { i, _ -> result[i] }
            db.withTransaction {
                for (page in done.map { it.imageId }.chunked(200)) images.markDeletedFromStatus(page, System.currentTimeMillis(), "quarantined")
                for (page in done.map { it.id }.chunked(200)) cleanup.deleteQuarantineBatch(page)
            }
            done.forEach { it.thumbnailPath?.let { p -> runCatching { File(p).delete() } } }
            val deleted = done.mapTo(HashSet()) { it.id }
            for (item in ready) {
                val removed = item.records.filter { it.id in deleted }
                val count = removed.size
                val complete = count == item.records.size
                item.result = PictureDeleteResult(pictures = if (complete) 1 else 0, files = count, selectedProcessed = item.group.selectedIds.size, partial = if (!complete) 1 else 0,
                    bytes = removed.sumOf { it.size })
            }
        }
    }.sum()

    /** 已恢复、原位置已有文件、恢复失败 */
    enum class RestoreOutcome { RESTORED, OCCUPIED, FAILED }

    /** [archive]：接替了归档过的旧记录、需要接着归档的新图；[problem] 是恢复失败的原因 */
    data class RestoreResult(val outcome: RestoreOutcome, val archive: List<Long> = emptyList(), val problem: SkipReason? = null)

    private fun failed(problem: SkipReason) = RestoreResult(RestoreOutcome.FAILED, problem = problem)

    /** 恢复一组。原位置已有文件时默认不动；[keepExisting] 时保留现有的文件，删掉回收站里的副本 */
    suspend fun restore(records: List<QuarantineEntity>, keepExisting: Boolean = false): RestoreResult = restoreGroups(listOf(records), keepExisting).single()

    /**
     * 批量恢复，规则同 [restore]，结果与 [groups] 一一对应。
     * 同一张图有几份时原位置相同，先送回一份，其余按原位置已有文件处理
     */
    suspend fun restoreGroups(groups: List<List<QuarantineEntity>>, keepExisting: Boolean = false): List<RestoreResult> {
        val results = MutableList(groups.size) { failed(SkipReason.FAILED) }
        val (claimed, later) = groups.indices
            .filter { i -> groups[i].isNotEmpty() && groups[i].all { it.state == "ready" } && inFlight.claim(groups[i].map { it.imageId }) }
            .partition { i -> restoring.claim(groups[i].map { it.originalPath }) }
        for (i in later) { release(groups[i].map { it.imageId });results[i] = RestoreResult(RestoreOutcome.OCCUPIED) }
        try {
            val records = claimed.flatMap { groups[it] }
            if (records.isEmpty()) return results
            val sources = states(records.map { it.quarantinePath }).let { list -> records.indices.associate { records[it].id to list[it] } }
            val targets = rawStats(records.map { it.originalPath }).let { list -> records.indices.associateTo(HashMap()) { records[it].id to list[it] } }
            // QQ 留下的空文件不算占着原位置
            val empty = records.filter { state(targets.getValue(it.id))?.size == 0L }
            empty.zip(delete(empty.map { it.originalPath }, empty.map { state(targets.getValue(it.id))!!.stamp })) { record, gone -> if (gone) targets[record.id] = "M" }
            // 现有的文件读不了时不能用它代替回收站里的
            val existing = if (keepExisting) records.filter { targets.getValue(it.id).startsWith("S|") } else emptyList()
            val unreadable = existing.zip(readable(existing.map { it.originalPath })).filter { !it.second }.mapTo(HashSet()) { it.first.id }
            val indexed = records.map { it.originalPath }.distinct().chunked(SQL_CHUNK).flatMap { images.getAnyByPaths(it) }.associateBy { it.path }
            val plans = ArrayList<RestorePlan>()
            for (i in claimed) {
                val group = groups[i]
                if (group.any { sources[it.id]?.size != it.size }) { results[i] = failed(SkipReason.LOST);continue }
                // 只看磁盘：库里的行可能没有文件，当成有文件会把回收站里唯一的一份删掉
                val occupied = group.filter { targets.getValue(it.id).startsWith("S|") }
                if (group.any { it !in occupied && targets.getValue(it.id) != "M" || it.id in unreadable }) { results[i] = failed(SkipReason.DENIED);continue }
                // 那里的图正在移动，先不动
                if (group.any { it !in occupied && indexed[it.originalPath]?.status.orEmpty().endsWith("_pending") }) continue
                if (occupied.isNotEmpty() && !keepExisting) { results[i] = RestoreResult(RestoreOutcome.OCCUPIED);continue }
                plans += RestorePlan(i, group.filter { it !in occupied }, occupied)
            }
            val moving = plans.flatMap { it.moving }
            val problems = HashMap<Long, SkipReason>()
            if (moving.isNotEmpty()) {
                db.withTransaction {
                    for (page in moving.chunked(SQL_CHUNK)) {
                        images.releaseStalePaths(page.map { it.originalPath })
                        check(cleanup.markQuarantineRestoringBatch(page.map { it.id }) == page.size)
                    }
                    for (record in moving) check(images.markRestorePending(record.imageId, record.originalPath) == 1)
                }
                val stamps = moving.map { sources.getValue(it.id)!!.stamp }
                val direct = if (restoreRenames) move(moving.map { it.quarantinePath }, moving.map { it.originalPath }, stamps) else List(moving.size) { false }
                if (restoreRenames && moving.size >= RENAME_PROBE && direct.none { it }) restoreRenames = false
                // 改名送不回去的复制回去
                val failed = moving.indices.filter { !direct[it] }
                val copied = chunks(failed.size, 1, background) { page -> page.map { k -> moving[failed[k]].let { copyBack(it, sources.getValue(it.id)!!) } } }
                failed.zip(copied) { i, problem -> if (problem != null) problems[moving[i].id] = problem }
            }
            return withContext(NonCancellable) {
                val done = ArrayList<RestorePlan>()
                for (plan in plans) {
                    val problem = plan.moving.firstNotNullOfOrNull { problems[it.id] }
                    if (problem == null) { done += plan;continue }
                    reconcileRestore(plan.moving)
                    results[plan.index] = failed(problem)
                }
                for (plan in done) {
                    val archive = if (plan.taken.isEmpty()) emptyList() else useExisting(plan.taken, plan.taken.map { sources.getValue(it.id)!!.stamp }, indexed)
                    results[plan.index] = RestoreResult(RestoreOutcome.RESTORED, archive)
                }
                finishRestore(done.flatMap { it.moving })
                results
            }
        } finally {
            for (record in claimed.flatMap { groups[it] }) { inFlight.remove(record.imageId);restoring.remove(record.originalPath) }
        }
    }

    /** [moving] 送回原位置；[taken] 原位置已有文件，用现有的 */
    private class RestorePlan(val index: Int, val moving: List<QuarantineEntity>, val taken: List<QuarantineEntity>)

    private val restoring: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** 一批全都改名失败后就不再先试改名 */
    @Volatile private var restoreRenames = true

    /**
     * 原位置已有文件时用现有的：新文件已入库的，旧记录作废，归档过的由新图接着归档；没入库的，旧记录指回原位置。
     * 先改库再删副本，删不掉的只是留在私有目录里的文件。返回要接着归档的新图
     */
    private suspend fun useExisting(taken: List<QuarantineEntity>, stamps: List<String>, indexed: Map<String, ImageEntity>): List<Long> {
        val olds = taken.map { it.imageId }.chunked(SQL_CHUNK).flatMap { images.getAnyByIds(it) }.associateBy { it.id }
        val archive = ArrayList<Long>()
        val now = System.currentTimeMillis()
        db.withTransaction {
            for (record in taken) {
                val current = indexed[record.originalPath]
                if (current != null) {
                    images.markDeletedFromStatus(listOf(record.imageId), now, "quarantined")
                    if (olds[record.imageId]?.isArchived == true) archive += current.id
                } else {
                    check(images.markRestorePending(record.imageId, record.originalPath) == 1)
                    check(images.finalizeRestore(record.imageId, now) == 1)
                }
                cleanup.deleteQuarantine(record.id)
            }
        }
        val gone = delete(taken.map { it.quarantinePath }, stamps)
        if (!gone.all { it }) Timber.w("Restore: %d trash copies left after keeping existing files", gone.count { !it })
        taken.forEach { it.thumbnailPath?.let { path -> runCatching { File(path).delete() } } }
        return archive
    }

    suspend fun reconcileByRecord(record: QuarantineEntity): Int {
        val records = cleanup.getQuarantineGroup(record.groupId ?: return 0)
        if (!inFlight.claim(records.map { it.imageId })) return 0
        try {
            return if (records.any { it.state == "restoring" }) {
                reconcileRestore(records);0
            } else if (records.any { it.state == "pending" }) reconcile(records) else 0
        } finally { release(records.map { it.imageId }) }
    }

    /** 没完成的移动优先整组回滚；回滚不了的留在回收站，不能删除 */
    private suspend fun reconcile(records: List<QuarantineEntity>): Int {
        val pending = records.filter { cleanup.getQuarantineById(it.id)?.state == "pending" }
        if (pending.isEmpty()) return 0
        val original = rawStats(pending.map { it.originalPath })
        val destinations = states(pending.map { it.quarantinePath })
        if (pending.indices.all { original[it] == "M" && destinations[it]?.size == pending[it].size }) {
            db.withTransaction {
                for (page in pending.map { it.imageId }.chunked(200)) images.finalizeQuarantine(page)
                for (r in pending) cleanup.markQuarantineReady(r.id, r.thumbnailPath)
            }
            return pending.size
        }
        val moved = pending.indices.filter { original[it] == "M" && destinations[it]?.size == pending[it].size }
        if (moved.isNotEmpty()) move(moved.map { pending[it].quarantinePath }, moved.map { pending[it].originalPath }, moved.map { destinations[it]!!.stamp })
        val afterOriginal = rawStats(pending.map { it.originalPath })
        var trash = rawStats(pending.map { it.quarantinePath })
        // 复制中断的：原文件没变，或副本不完整，副本作废
        val copies = pending.indices.filter { i ->
            val source = state(afterOriginal[i])
            val copy = state(trash[i])
            source != null && copy != null && (source.stamp == pending[i].sourceStamp || copy.size != pending[i].size)
        }
        if (copies.isNotEmpty()) {
            delete(copies.map { pending[it].quarantinePath }, copies.map { state(trash[it])!!.stamp })
            trash = rawStats(pending.map { it.quarantinePath })
        }
        var held = 0
        db.withTransaction {
            for (i in pending.indices) {
                val record = pending[i]
                if (state(trash[i])?.size == record.size) {
                    // 原路径上可能是 QQ 重新下载的文件，不能据此删掉副本
                    images.finalizeQuarantine(listOf(record.imageId))
                    cleanup.markQuarantineReady(record.id, record.thumbnailPath)
                    held++
                } else if (afterOriginal[i].startsWith("S|") && trash[i] == "M") {
                    images.rollbackQuarantinePending(listOf(record.imageId))
                    cleanup.deleteQuarantine(record.id)
                }
            }
        }
        return held
    }

    /** 改名送不回时复制回去，属主与权限按 QQ 的目录设置，核对大小后再删副本，成功时为 null；中途退出由 [reconcileRestore] 收尾 */
    private suspend fun copyBack(record: QuarantineEntity, source: State): SkipReason? {
        // 副本多是应用自己写的，直接读；读不了的再经特权进程读
        val content = runCatching { ParcelFileDescriptor.open(File(record.quarantinePath), ParcelFileDescriptor.MODE_READ_ONLY) }.getOrNull()
            ?: bound.callWithTimeout(onAbandoned = { it?.close() }) { it.openRead(record.quarantinePath) } ?: return SkipReason.FAILED
        val code = content.use { pfd -> bound.callWithTimeout(timeoutMs = COPY_TIMEOUT_MS) { it.writeFileChecked(record.originalPath, pfd, source.mtime) } }
        SkipReason.ofWrite(code)?.let { return it }
        val done = states(listOf(record.originalPath)).single()?.size == record.size && delete(listOf(record.quarantinePath), listOf(source.stamp)).single()
        return if (done) null else SkipReason.FAILED
    }

    private suspend fun readable(paths: List<String>): List<Boolean> = chunks(paths.size, 200) { page ->
        HeaderBatchCodec.unpack(bound.callWithTimeout { it.readHeaders(page.map { i -> paths[i] }.toTypedArray(), 1) }, page.size).map { it != null }
    }

    private suspend fun reconcileRestore(records: List<QuarantineEntity>) {
        val current = records.mapNotNull { cleanup.getQuarantineById(it.id) }.filter { it.state == "restoring" }
        if (current.isEmpty()) return
        val original = states(current.map { it.originalPath })
        var quarantine = rawStats(current.map { it.quarantinePath })
        // 已送回但没来得及删的副本，删掉
        val copied = current.indices.filter { original[it]?.size == current[it].size && state(quarantine[it])?.size == current[it].size }
        if (copied.isNotEmpty()) {
            delete(copied.map { current[it].quarantinePath }, copied.map { state(quarantine[it])!!.stamp })
            quarantine = rawStats(current.map { it.quarantinePath })
        }
        if (current.indices.all { original[it]?.size == current[it].size && quarantine[it] == "M" }) { finishRestore(current);return }
        val moved = current.indices.filter { original[it]?.size == current[it].size && quarantine[it] == "M" }
        if (moved.isNotEmpty()) move(moved.map { current[it].originalPath }, moved.map { current[it].quarantinePath }, moved.map { original[it]!!.stamp })
        val afterOriginal = rawStats(current.map { it.originalPath })
        val afterQuarantine = states(current.map { it.quarantinePath })
        // 已送回、又退不回回收站的，算恢复成功
        val stayed = moved.filter { afterOriginal[it].startsWith("S|") && afterQuarantine[it] == null }
        if (stayed.isNotEmpty()) finishRestore(stayed.map { current[it] })
        db.withTransaction {
            for (i in current.indices) if (afterOriginal[i] == "M" && afterQuarantine[i]?.size == current[i].size) {
                images.rollbackRestorePending(current[i].imageId)
                cleanup.rollbackQuarantineRestore(current[i].id)
            }
        }
    }

    private suspend fun finishRestore(records: List<QuarantineEntity>) {
        if (records.isEmpty()) return
        val now = System.currentTimeMillis()
        db.withTransaction {
            for (page in records.chunked(SQL_CHUNK)) {
                check(images.finalizeRestoreBatch(page.map { it.imageId }, now) == page.size)
                check(cleanup.deleteQuarantineBatch(page.map { it.id }) == page.size)
            }
        }
        records.forEach { it.thumbnailPath?.let { path -> runCatching { File(path).delete() } } }
    }

    /** 把组里还没入库的文件登记入库；读不了或认不出格式的留在原处 */
    private suspend fun register(groups: List<PictureFileGroup>): List<Item> {
        val newAssets = groups.flatMap { group -> group.assets.filter { it.id == null } }
        val types = HashMap<String, MagicBytesDetector.ImageType>()
        for (page in newAssets.chunked(200)) {
            val packed = bound.callWithTimeout { it.readHeaders(page.map { p -> p.path }.toTypedArray(), 32) }
            val headers = HeaderBatchCodec.unpack(packed, page.size)
            for (i in page.indices) headers[i]?.let { h -> MagicBytesDetector.detect(h)?.let { types[page[i].path] = it } }
        }
        val usable = groups.map { group -> group.copy(assets = group.assets.filter { it.id != null || it.path in types }) }
        return db.withTransaction {
        val now = System.currentTimeMillis()
        val drafts = usable.flatMap { group -> group.assets.filter { it.id == null } }.map { asset ->
            ImageEntity(path = asset.path, sourceType = asset.sourceType, variantGroup = QqCachePaths.familyKey(asset.path),
                size = asset.size, mtime = asset.mtime, firstSeen = now, lastSeen = now,
                mime = types.getValue(asset.path).mime, width = 0, height = 0, isAnimated = types.getValue(asset.path).isAnimated,
                status = if (asset.sourceType == "chatthumb") "thumbnail_trash" else "active")
        }
        for (page in drafts.chunked(200)) images.insertAll(page)
        val rows = usable.flatMap { group -> group.assets.map { it.path } }.chunked(200).flatMap { images.getAnyByPaths(it) }.associateBy { it.path }
        usable.map { group -> Item(group, group.assets.mapNotNull { rows[it.path] }) }
        }
    }

    /** 全部占住才算成功，差一个就都放开 */
    private fun <T> MutableSet<T>.claim(keys: List<T>): Boolean = synchronized(this) {
        val added = ArrayList<T>()
        for (key in keys) {
            if (!add(key)) { added.forEach { remove(it) };return@synchronized false }
            added += key
        }
        true
    }
    private fun release(ids: List<Long>) { ids.forEach { inFlight.remove(it) } }
    private suspend fun rawStats(paths: List<String>): List<String> = chunks(paths.size, 200) { page ->
        bound.callWithTimeout { it.statFiles(page.map { i -> paths[i] }.toTypedArray()) }.also { check(it.size == page.size) }.toList()
    }
    private suspend fun states(paths: List<String>): List<State?> = rawStats(paths).map { state(it) }
    private fun state(raw: String): State? { val p = raw.split('|');return if (p.size == 4 && p[0] == "S") State(p[1].toLong(), p[2].toLong(), p[3]) else null }
    private suspend fun move(sources: List<String>, targets: List<String>, stamps: List<String>): List<Boolean> = chunks(sources.size, 100) { page ->
        mutate { ops -> ops.moveFilesChecked(page.map { sources[it] }.toTypedArray(), page.map { targets[it] }.toTypedArray(), page.map { stamps[it] }.toTypedArray()) }
            .also { check(it.size == page.size) }.toList()
    }
    private suspend fun delete(paths: List<String>, stamps: List<String>): List<Boolean> = chunks(paths.size, 100) { page ->
        mutate { ops -> ops.deleteFilesChecked(page.map { paths[it] }.toTypedArray(), page.map { stamps[it] }.toTypedArray()) }
            .also { check(it.size == page.size) }.toList()
    }

    /** 特权进程的移动与删除不能中途停止，要等它做完，否则对账时会弄丢图 */
    private suspend fun <T> mutate(call: (IFileOps) -> T): T = withContext(NonCancellable) { bound.callWithTimeout(block = call) }

    /** 分块的特权批量调用，几块同时进行，结果按原顺序拼回 */
    private suspend fun <T> chunks(size: Int, chunk: Int, context: CoroutineDispatcher = Dispatchers.IO, call: suspend (List<Int>) -> List<T>): List<T> = coroutineScope {
        val permits = Semaphore(PARALLELISM)
        (0 until size).chunked(chunk).map { page -> async(context) { permits.withPermit { call(page) } } }.awaitAll().flatten()
    }

    private companion object {
        /** 不超过旧版 SQLite 的变量上限（999） */
        const val SQL_CHUNK = 900
        /** 缩略图解码与特权调用的并发数 */
        const val PARALLELISM = 4
        /** 大原图要写几十 MB */
        const val COPY_TIMEOUT_MS = 60_000L
        /** 一批里至少这么多个文件都改名失败，才认定改名移不进来 */
        const val RENAME_PROBE = 10
        const val COPY_BUFFER = 256 * 1024
        /** 复制一批的大小上限，存储快满时按剩余空间更小 */
        const val COPY_BATCH_BYTES = 64L * 1024 * 1024

        /** 缩略图与复制用的低优先级线程，删除期间浏览图片优先 */
        val background: CoroutineDispatcher by lazy {
            Executors.newFixedThreadPool(PARALLELISM) { task ->
                Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);task.run() }, "qalbum-trash").apply { isDaemon = true }
            }.asCoroutineDispatcher()
        }
    }
}
