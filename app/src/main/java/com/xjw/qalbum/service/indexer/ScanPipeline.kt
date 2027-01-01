package com.xjw.qalbum.service.indexer

import android.os.RemoteException
import androidx.room.withTransaction
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.dao.DirSnapshotDao
import com.xjw.qalbum.data.db.dao.ImageDao
import com.xjw.qalbum.data.db.entity.DirSnapshotEntity
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.domain.model.FileInfo
import com.xjw.qalbum.domain.model.ScanProgress
import com.xjw.qalbum.fileops.FileOpsImpl
import com.xjw.qalbum.qq.QqCachePaths
import com.xjw.qalbum.service.indexer.transport.DirListing
import com.xjw.qalbum.service.indexer.transport.DirStat
import com.xjw.qalbum.service.indexer.transport.DirectoryReadException
import com.xjw.qalbum.service.indexer.transport.ScanTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.io.IOException

enum class ScanMode {
    /** 增量：只看修改时间变了的目录 */
    INCREMENTAL,

    /** 全量：核对所有文件，只读新增和变化的文件头 */
    FULL,

    /** 深度校验：没变化的也重读文件头，改正认错的格式 */
    DEEP_VERIFY,
}

/**
 * 扫描：列出目录并与上次的快照比对，再分批列文件、认图、写库。
 * 图片与目录快照在同一个事务里提交，中断后没提交的目录下次重扫。
 * 读不了的图先从图库隐藏（标为 missing），能读了再恢复；全都没有权限时算失败，索引不动
 */
class ScanPipeline(
    private val db: AppDatabase,
    private val imageDao: ImageDao,
    private val dirSnapshotDao: DirSnapshotDao,
    /** 文件访问没就绪时为 null */
    private val openTransport: suspend () -> ScanTransport?,
    /** 扫描结束后的维护（见 ArchiveManager.sync） */
    private val afterScan: suspend () -> Unit = {},
) {

    /** 定时与手动扫描可能同时发起，排队进行 */
    private val scanMutex = Mutex()

    fun scan(chatpicRoot: String, mode: ScanMode): Flow<ScanProgress> = channelFlow {
        scanMutex.withLock { runScan(chatpicRoot, mode) }
    }.flowOn(Dispatchers.IO)

    /** 读文件的连接：断开后重连一次并重做那一步 */
    private inner class Connection(@Volatile var transport: ScanTransport) {
        private val lock = Mutex()

        suspend fun <T> use(step: suspend (ScanTransport) -> T): T {
            val used = transport
            return try {
                step(used)
            } catch (e: Exception) {
                // 目录读不了时换连接也没用
                if (e !is RemoteException && e !is IOException) throw e
                // 连接多半是因为取消才断开的
                currentCoroutineContext().ensureActive()
                lock.withLock {
                    // 同时进行的另一步可能已经重连
                    if (transport === used) {
                        Timber.w(e, "ScanPipeline: transport failure, rebuilding to retry")
                        used.close()
                        transport = openTransport() ?: throw e
                    }
                }
                step(transport)
            }
        }
    }

    private suspend fun ProducerScope<ScanProgress>.runScan(chatpicRoot: String, mode: ScanMode) {
        val startedAt = System.currentTimeMillis()
        // 末尾多一个 '/'，拼出的路径就与库里的全对不上，会把整个库重复插入一遍
        val root = chatpicRoot.trim().trimEnd('/')
        if (root.isBlank()) {
            send(ScanProgress.Failed("未设置图片目录，请前往「设置 → 扫描」", "no_path"))
            return
        }
        val transport = openTransport()
        if (transport == null) {
            send(ScanProgress.Failed("文件访问未授权，请前往「设置 → 文件访问」", "no_access"))
            return
        }
        val connection = Connection(transport)

        try {
            // ---- 列出图片目录 ----
            send(ScanProgress.Enumerating(0))
            val fsDirs = ArrayList<DirStat>(4096)
            // 读不了的来源目录先跳过
            val deniedSources = LinkedHashMap<String, DirectoryReadException>()
            for (src in SOURCE_DIRS) {
                val dir = "$root/$src"
                try {
                    fsDirs += connection.use { it.listSubdirs(dir) }
                } catch (e: DirectoryReadException) {
                    deniedSources[dir] = e
                }
                send(ScanProgress.Enumerating(fsDirs.size))
            }
            deniedSources.values.firstOrNull()?.let { if (fsDirs.isEmpty()) throw it }

            // ---- 与上次的目录快照比 ----
            val rootPrefix = "$root/"
            // 跳过的目录不参与比对，不能算消失
            val deniedPrefixes = deniedSources.keys.map { "$it/" }
            val recorded = dirSnapshotDao.listAll()
            // 旧版本没给有图读不了的目录记快照，这样的目录消失后由全量扫描发现
            val unrecorded = if (mode == ScanMode.INCREMENTAL) emptyList() else {
                val paths = recorded.mapTo(HashSet()) { it.dirPath }
                SOURCE_DIRS.flatMap { indexedDirs("$root/$it") }.filter { it !in paths }.map { DirSnapshotEntity(it, RESCAN, 0) }
            }
            // 换过图片目录时，旧目录里的图不再属于图库
            val (known, elsewhere) = (recorded + unrecorded).partition { it.dirPath.startsWith(rootPrefix) }
            val snapshots = known.filter { snapshot -> deniedPrefixes.none { snapshot.dirPath.startsWith(it) } }

            // 一个目录也没列到，可能是存储没挂载或路径填错，不能当成全部消失
            if (fsDirs.isEmpty()) {
                val rootChildren = connection.use { it.listSubdirs(root) }
                when {
                    rootChildren.isEmpty() -> {
                        send(ScanProgress.Failed("图片目录为空或无法读取，索引未改动：$root", "root_unreadable"))
                        return
                    }
                    rootChildren.none { it.path.substringAfterLast('/') in SOURCE_DIRS } -> {
                        send(ScanProgress.Failed("图片目录中没有 chatimg、chatraw 等子目录，请检查目录设置", "no_source_dirs"))
                        return
                    }
                    snapshots.isNotEmpty() -> {
                        send(ScanProgress.Failed("未读取到图片目录，扫描已中止，索引未改动", "nothing_listed"))
                        return
                    }
                    // 有来源目录但还没有图片，是正常的空库
                }
            }
            // 同一批的路径挨着，索引写得快
            fsDirs.sortBy { it.path }
            val dirDiff = DirDiffer.diff(fsDirs, snapshots)
            val toScan = if (mode == ScanMode.INCREMENTAL) dirDiff.toScan else fsDirs

            // ---- 消失的目录：里面的图标成已消失 ----
            // 没有权限的来源也一样，不留快照，能读了就会重扫
            val lockedPrefixes = deniedSources.values.filter { it.denied }.map { "${it.path}/" }
            val lockedDirs = known.map { it.dirPath }.filter { dir -> lockedPrefixes.any(dir::startsWith) }
            val goneDirs = dirDiff.deletedDirPaths + elsewhere.map { it.dirPath } + lockedDirs
            if (goneDirs.isNotEmpty()) {
                // 大半目录同时消失：可能是重装过 QQ，也可能是没列全，所以再列一遍。
                // shell 分不出读不了和空目录，一律中止
                val vanished = dirDiff.deletedDirPaths.size
                if (vanished >= VANISH_FUSE_MIN_DIRS && vanished * 2 > snapshots.size) {
                    val gone = dirDiff.deletedDirPaths.toHashSet()
                    val back = SOURCE_DIRS.map { "$root/$it" }.filterNot { it in deniedSources }
                        .any { dir -> connection.use { it.listSubdirs(dir) }.any { it.path in gone } }
                    if (back || !connection.transport.reportsUnreadable) {
                        send(
                            ScanProgress.Failed(
                                "$vanished/${snapshots.size} 个目录无法读取，扫描已中止，索引未改动",
                                "vanished",
                            ),
                        )
                        return
                    }
                }
                // 分块提交，避免长时间占住写锁
                for (chunk in goneDirs.chunked(VANISHED_DIR_TX_CHUNK)) {
                    db.withTransaction {
                        for (dir in chunk) {
                            imageDao.markMissingInPathRange("$dir/", "${dir}0", startedAt)
                        }
                        dirSnapshotDao.deleteByPaths(chunk)
                    }
                    send(ScanProgress.Enumerating(fsDirs.size))
                }
                // 上次完整读取的可能是另一个 QQ，重新读取后才能判断聊天记录是否已删除
                if (elsewhere.isNotEmpty()) db.qqSourceDao().setCompleteReadAt(0)
                Timber.i("ScanPipeline: ${goneDirs.size} dirs vanished or locked, rows marked missing")
            }

            // ---- 分批扫描，前后相邻的批同时进行 ----
            var processedDirs = 0
            var updatedFiles = 0
            var missingFiles = 0
            val deniedDirs = ArrayList<String>()
            var unreadable = 0
            if (toScan.isNotEmpty()) {
                send(ScanProgress.Indexing(0, toScan.size))
                toScan.chunked(DIR_BATCH).asFlow()
                    .map { dirs -> dirs to connection.use { it.listFiles(dirs.map(DirStat::path)) } }
                    .buffer(BATCHES_AHEAD)
                    .map { (dirs, listings) -> compare(connection, dirs, listings, verify = mode == ScanMode.DEEP_VERIFY) }
                    .buffer(BATCHES_AHEAD)
                    .collect { batch ->
                        commit(batch, startedAt)
                        updatedFiles += batch.newImages.size + batch.changedImages.size + batch.reviveIds.size + batch.mimeFixes.size
                        missingFiles += batch.missingIds.size
                        deniedDirs += batch.denied
                        unreadable += batch.unreadable
                        processedDirs += batch.dirs.size
                        send(ScanProgress.Indexing(processedDirs, toScan.size))
                    }
            }

            val via = connection.transport.name
            val skipped = deniedSources.size + deniedDirs.size
            if (skipped > 0) {
                Timber.w(
                    "ScanPipeline[$mode]: $skipped dirs unreadable via $via, skipped " +
                        "(e.g. ${deniedSources.keys.firstOrNull() ?: deniedDirs.first()})",
                )
            }
            Timber.i(
                "ScanPipeline[$mode] done via $via: dirs=${fsDirs.size} " +
                    "scanned=${toScan.size} pruned=${fsDirs.size - toScan.size} " +
                    "updated=$updatedFiles missing=$missingFiles skipped=$skipped unreadable=$unreadable " +
                    "in ${System.currentTimeMillis() - startedAt}ms",
            )
            runCatching { afterScan() }.onFailure { Timber.w(it, "ScanPipeline: after-scan maintenance failed") }
            send(ScanProgress.Done(updatedFiles, skipped, unreadable))
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: DirectoryReadException) {
            // 需要用户更换访问方式，不作为错误上报
            Timber.w(e, "ScanPipeline[$mode] directory access failed via ${connection.transport.name}")
            send(
                ScanProgress.Failed(
                    if (e.denied) "当前方式无权读取图片目录，请在「设置 → 文件访问」更换：${e.path}"
                    else "读取图片目录失败，错误码 ${e.errno}：${e.path}",
                    if (e.denied) "permission_denied" else "directory_io",
                ),
            )
        } catch (t: Throwable) {
            // 已取消，解绑引起的异常不算失败
            ensureActive()
            if (t is RemoteException || t is IOException) {
                // 重连后仍连不上特权服务，下次扫描再试
                Timber.w(t, "ScanPipeline[$mode] transport failed via ${connection.transport.name}")
                val detail = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                send(ScanProgress.Failed("文件访问服务出错，请重新扫描：$detail", t.javaClass.simpleName))
            } else {
                Timber.e(t, "ScanPipeline[$mode] failed")
                send(ScanProgress.Failed(t.message ?: "未知错误", t.javaClass.simpleName))
            }
        } finally {
            connection.transport.close()
        }
    }

    /** 库里来源目录 [source] 下有图的目录，每个只查第一张 */
    private suspend fun indexedDirs(source: String): List<String> = buildList {
        var from = "$source/"
        while (true) {
            val path = imageDao.firstPathInUse(from, "${source}0") ?: break
            val dir = path.substringBeforeLast('/')
            // 直接放在来源里的文件不归扫描管
            if (dir != source) add(dir)
            from = if (dir != source) "${dir}0" else "$path/"
        }
    }

    // ---- 一批目录 ----

    /** 一批目录的变更。[denied] 是读不了的目录，其中 [locked] 没有权限；[unread] 里有文件读不了，共 [unreadable] 张 */
    private class Batch(
        val dirs: List<DirStat>,
        val denied: List<String>,
        val locked: List<String>,
        val unread: Set<String>,
        val unreadable: Int,
        val newImages: List<ImageEntity>,
        val changedImages: List<ImageEntity>,
        val reviveIds: List<Long>,
        val missingIds: List<Long>,
        val mimeFixes: List<MimeFix>,
        val at: Long,
    )

    private class MimeFix(val id: Long, val mime: String, val isAnimated: Boolean)

    /** 与库里的行比对，读新增和变化的文件头；[verify] 时没变化的也核对格式 */
    private suspend fun compare(connection: Connection, dirs: List<DirStat>, listings: List<DirListing>, verify: Boolean): Batch {
        val newFiles = ArrayList<FileInfo>()
        val changed = ArrayList<Pair<FileInfo, ImageDao.ScanRow>>()
        val revived = ArrayList<Pair<FileInfo, ImageDao.ScanRow>>()
        val unchanged = ArrayList<Pair<FileInfo, ImageDao.ScanRow>>()
        val missingIds = ArrayList<Long>()
        val denied = ArrayList<String>()
        val locked = ArrayList<String>()
        for (listing in listings) {
            val files = listing.files
            if (files == null) {
                denied += listing.dir
                if (listing.denied) locked += listing.dir
                continue
            }
            val diff = FileClassifier.classify(
                // 跳过压缩、还原的临时文件；空文件认不出格式，会让目录每次都重扫
                fsFiles = files.filterNot { it.size == 0L || it.name.endsWith(FileOpsImpl.TEMP_SUFFIX) },
                dbRows = imageDao.listScanRowsInPathRange("${listing.dir}/", "${listing.dir}0"),
                collectUnchanged = verify,
            )
            newFiles += diff.newFiles
            changed += diff.changedFiles
            revived += diff.revivedFiles
            unchanged += diff.unchangedPairs
            missingIds += diff.missingIds
        }

        val indexed = changed + revived + unchanged
        val files = newFiles + indexed.map { it.first }
        val found = if (files.isEmpty()) emptyMap() else files.map { it.path }.let { paths -> paths.zip(connection.use { it.probe(paths) }).toMap() }
        val now = System.currentTimeMillis()
        val unread = files.filter { found[it.path] == null }
        // 读不了或已经不是图片的，看不了也删不掉，先不显示
        indexed.mapNotNullTo(missingIds) { (file, row) -> row.id.takeIf { found[file.path]?.type == null } }
        fun images(from: List<FileInfo>): List<ImageEntity> = from.mapNotNull { file ->
            found[file.path]?.let { image -> image.type?.let { buildEntity(file, it, image.width, image.height, now) } }
        }
        return Batch(
            dirs = dirs,
            denied = denied,
            locked = locked,
            unread = unread.mapTo(HashSet()) { it.path.substringBeforeLast('/') },
            unreadable = unread.size,
            newImages = images(newFiles),
            changedImages = images(changed.map { it.first }),
            reviveIds = revived.mapNotNull { (file, row) -> row.id.takeIf { found[file.path]?.type != null } },
            missingIds = missingIds,
            mimeFixes = unchanged.mapNotNull { (file, row) ->
                found[file.path]?.type?.takeIf { it.mime != row.mime || it.isAnimated != row.isAnimated }?.let { MimeFix(row.id, it.mime, it.isAnimated) }
            },
            at = now,
        )
    }

    private suspend fun commit(batch: Batch, scanStart: Long) = db.withTransaction {
        batch.newImages.chunked(INSERT_CHUNK).forEach { imageDao.insertAll(it) }
        if (batch.changedImages.isNotEmpty()) imageDao.updateBatchFromScan(batch.changedImages)
        batch.reviveIds.chunked(DB_VAR_LIMIT).forEach { imageDao.reviveByIds(it) }
        batch.missingIds.chunked(DB_VAR_LIMIT).forEach { imageDao.markMissingByIds(it, scanStart) }
        for (fix in batch.mimeFixes) imageDao.fixMimeType(fix.id, fix.mime, fix.isAnimated)
        for (dir in batch.locked) imageDao.markMissingInPathRange("$dir/", "${dir}0", scanStart)
        if (batch.unread.isNotEmpty()) Timber.w("ScanPipeline: files unreadable in ${batch.unread.size} dirs (e.g. ${batch.unread.first()}), rescanning next time")
        // 没读全的下次再扫。快照还是要留，否则目录消失时发现不了
        dirSnapshotDao.upsertAll(
            batch.dirs.map { dir ->
                DirSnapshotEntity(dir.path, mtime = if (dir.path in batch.unread || dir.path in batch.denied) RESCAN else dir.mtimeMs, scannedAt = batch.at)
            },
        )
    }

    /** 路径结构：…/{来源}/{三字符}/{文件名} */
    private fun buildEntity(file: FileInfo, type: MagicBytesDetector.ImageType, width: Int, height: Int, now: Long): ImageEntity {
        val pathParts = file.path.split('/')
        val sourceType = pathParts.getOrNull(pathParts.size - 3) ?: "unknown"
        return ImageEntity(
            path = file.path,
            sourceType = sourceType,
            variantGroup = QqCachePaths.familyKey(file.path),
            size = file.size,
            mtime = file.lastModified,
            firstSeen = now,
            lastSeen = now,
            mime = type.mime,
            width = width,
            height = height,
            isAnimated = type.isAnimated,
            // QQ 缩略图不进图库
            status = if (sourceType == "chatthumb") "thumbnail_trash" else "active",
        )
    }

    companion object {
        /** 扫描的子目录 */
        val SOURCE_DIRS = listOf("chatimg", "chatraw", "chatthumb", "temp")

        /** 一批一个事务：太小时间花在提交上，太大占内存、长时间占住写锁 */
        private const val DIR_BATCH = 256

        /** 列文件、认图各比后一步最多提前这么多批 */
        private const val BATCHES_AHEAD = 1

        private const val INSERT_CHUNK = 500

        /** 快照里的修改时间写成这个，下次一定重扫 */
        private const val RESCAN = -1L

        /** 旧版 SQLite 一条语句最多 999 个参数 */
        private const val DB_VAR_LIMIT = 900

        private const val VANISHED_DIR_TX_CHUNK = 256

        /** 消失的目录少于这么多时不用再确认 */
        private const val VANISH_FUSE_MIN_DIRS = 64
    }
}
