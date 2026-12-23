package com.xjw.qalbum.service.indexer

import android.os.RemoteException
import android.system.OsConstants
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

/** 扫描档位 */
enum class ScanMode {
    /** 增量：只看修改时间变了的目录 */
    INCREMENTAL,

    /** 全量：核对所有目录里的文件，只对新增和变化的读文件头 */
    FULL,

    /** 深度校验：没变化的文件也重读文件头，改正以前认错的格式 */
    DEEP_VERIFY,
}

/**
 * 扫描：列出图片目录 → 与上次的目录快照比，挑出要看的 → 分批列文件、与库里的行比对、认新图、写库。
 *
 * 一批只涉及 [DIR_BATCH] 个目录；行变更与目录快照在同一个事务里提交，中断后没提交的目录下次自然重扫。
 * 读不了的目录跳过、索引原样保留，一个也读不了时才整场失败。
 */
class ScanPipeline(
    private val db: AppDatabase,
    private val imageDao: ImageDao,
    private val dirSnapshotDao: DirSnapshotDao,
    /** 一般是 ScanTransportFactory.create；文件访问没就绪时为 null */
    private val openTransport: suspend () -> ScanTransport?,
    /** 扫描结束后的维护：新入库 / 重新出现的版本跟随已归档的图（见 ArchiveManager.sync） */
    private val afterScan: suspend () -> Unit = {},
) {

    /** 定时扫描与手动扫描可能同时发起，排队进行，免得重复插入 */
    private val scanMutex = Mutex()

    fun scan(chatpicRoot: String, mode: ScanMode): Flow<ScanProgress> = channelFlow {
        scanMutex.withLock { runScan(chatpicRoot, mode) }
    }.flowOn(Dispatchers.IO)

    /** 读文件的连接。断了（特权进程没了、shell 被杀）重连一次，把那一步重做，仍失败才让整场失败 */
    private inner class Connection(@Volatile var transport: ScanTransport) {
        private val lock = Mutex()

        suspend fun <T> use(step: suspend (ScanTransport) -> T): T {
            val used = transport
            return try {
                step(used)
            } catch (e: Exception) {
                // 目录读不了（DirectoryReadException）换个连接也一样，不重试
                if (e !is RemoteException && e !is IOException) throw e
                // 已经取消了就不再重连，连接多半正是因为取消才断的
                currentCoroutineContext().ensureActive()
                lock.withLock {
                    // 同时进行的另一步可能已经重连过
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
        // 设置里存的已经去掉末尾的 '/'；有的话拼出的路径带双斜杠，与库里的全对不上，整个库会被重复插入一遍
        val root = chatpicRoot.trim().trimEnd('/')
        if (root.isBlank()) {
            send(ScanProgress.Failed("图片目录为空，先在「设置 → 扫描」里填写", "no_path"))
            return
        }
        val transport = openTransport()
        if (transport == null) {
            send(ScanProgress.Failed("文件访问未就绪，先在「设置 → 文件访问」里授权", "no_access"))
            return
        }
        val connection = Connection(transport)

        try {
            // ---- 列出图片目录 ----
            send(ScanProgress.Enumerating(0))
            val fsDirs = ArrayList<DirStat>(4096)
            // 读不了的来源目录（如 Shizuku 读不了 QQ 只给自己开权限的目录）先跳过，读得了的照常扫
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
            // 跳过的来源目录不参与比对：它下面的目录不能算「消失」
            val deniedPrefixes = deniedSources.keys.map { "$it/" }
            val snapshots = dirSnapshotDao.listAll().filter { snapshot ->
                snapshot.dirPath.startsWith(rootPrefix) && deniedPrefixes.none { snapshot.dirPath.startsWith(it) }
            }

            // 一个目录也没列到不等于目录真没了（存储没挂载、路径填错也一样），直接往下走会把全库标成已消失：先看根目录
            if (fsDirs.isEmpty()) {
                val rootChildren = connection.use { it.listSubdirs(root) }
                when {
                    rootChildren.isEmpty() -> {
                        send(ScanProgress.Failed("图片目录读不到或为空：$root（索引未改动）", "root_unreadable"))
                        return
                    }
                    rootChildren.none { it.path.substringAfterLast('/') in SOURCE_DIRS } -> {
                        send(ScanProgress.Failed("这里没有 chatimg、chatraw 等子目录，检查一下图片目录", "no_source_dirs"))
                        return
                    }
                    snapshots.isNotEmpty() -> {
                        send(ScanProgress.Failed("这次没读到任何图片目录，已中止扫描（索引未改动）", "nothing_listed"))
                        return
                    }
                    // 有来源目录、还没有图片，也没扫过：正常的空库
                }
            }
            // 按路径排好：同一批的图在路径索引里挨着，写得快
            fsDirs.sortBy { it.path }
            val dirDiff = DirDiffer.diff(fsDirs, snapshots)
            val toScan = if (mode == ScanMode.INCREMENTAL) dirDiff.toScan else fsDirs

            // ---- 消失的目录：里面的图标成已消失 ----
            if (dirDiff.deletedDirPaths.isNotEmpty()) {
                // 大半目录同时没了：重装过 QQ、清过缓存时是真的，列目录出了岔子时不是。再列一遍，还是没有才算数。
                // shell 分不出「读不了」和「空目录」，列几遍都一样，一律中止
                val vanished = dirDiff.deletedDirPaths.size
                if (vanished >= VANISH_FUSE_MIN_DIRS && vanished * 2 > snapshots.size) {
                    val gone = dirDiff.deletedDirPaths.toHashSet()
                    val back = SOURCE_DIRS.map { "$root/$it" }.filterNot { it in deniedSources }
                        .any { dir -> connection.use { it.listSubdirs(dir) }.any { it.path in gone } }
                    if (back || !connection.transport.reportsUnreadable) {
                        send(
                            ScanProgress.Failed(
                                "$vanished/${snapshots.size} 个目录这次读不到，已中止扫描（索引未改动）",
                                "vanished",
                            ),
                        )
                        return
                    }
                }
                // 分块提交：可能有上万个目录，一个事务会长时间占住写锁
                for (chunk in dirDiff.deletedDirPaths.chunked(VANISHED_DIR_TX_CHUNK)) {
                    db.withTransaction {
                        for (dir in chunk) {
                            imageDao.markMissingInPathRange("$dir/", "${dir}0", startedAt)
                        }
                        dirSnapshotDao.deleteByPaths(chunk)
                    }
                    send(ScanProgress.Enumerating(fsDirs.size))
                }
                Timber.i("ScanPipeline: ${dirDiff.deletedDirPaths.size} dirs vanished, rows marked missing")
            }

            // ---- 分批扫描目录：列文件、认图、写库各在前后相邻的批上同时进行 ----
            var processedDirs = 0
            var updatedFiles = 0
            var missingFiles = 0
            val deniedDirs = ArrayList<String>()
            if (toScan.isNotEmpty()) {
                send(ScanProgress.Indexing(0, toScan.size))
                toScan.chunked(DIR_BATCH).asFlow()
                    .map { dirs -> dirs to connection.use { it.listFiles(dirs.map(DirStat::path)) } }
                    .buffer(BATCHES_AHEAD)
                    .map { (dirs, listings) -> compare(connection, dirs, listings, verify = mode == ScanMode.DEEP_VERIFY) }
                    .buffer(BATCHES_AHEAD)
                    .collect { batch ->
                        commit(batch, startedAt)
                        updatedFiles += batch.newImages.size + batch.changedImages.size + batch.mimeFixes.size
                        missingFiles += batch.missingIds.size
                        deniedDirs += batch.denied
                        processedDirs += batch.dirs.size
                        send(ScanProgress.Indexing(processedDirs, toScan.size))
                    }
            }

            val via = connection.transport.name
            val skipped = deniedSources.size + deniedDirs.size
            if (skipped > 0) {
                Timber.w(
                    "ScanPipeline[$mode]: $skipped dirs unreadable via $via, skipped with index kept " +
                        "(e.g. ${deniedSources.keys.firstOrNull() ?: deniedDirs.first()})",
                )
            }
            Timber.i(
                "ScanPipeline[$mode] done via $via: dirs=${fsDirs.size} " +
                    "scanned=${toScan.size} pruned=${fsDirs.size - toScan.size} " +
                    "updated=$updatedFiles missing=$missingFiles skipped=$skipped " +
                    "in ${System.currentTimeMillis() - startedAt}ms",
            )
            runCatching { afterScan() }.onFailure { Timber.w(it, "ScanPipeline: after-scan maintenance failed") }
            send(ScanProgress.Done(updatedFiles, skipped))
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: DirectoryReadException) {
            // 当前访问方式读不了图片目录：要用户换方式的环境问题，不当成程序错误上报
            Timber.w(e, "ScanPipeline[$mode] directory access failed via ${connection.transport.name}")
            val denied = e.errno == OsConstants.EACCES || e.errno == OsConstants.EPERM
            send(
                ScanProgress.Failed(
                    if (denied) "当前访问方式没有图片目录的读取权限，请在「设置 → 文件访问」更换方式：${e.path}"
                    else "读取图片目录失败（errno=${e.errno}）：${e.path}",
                    if (denied) "permission_denied" else "directory_io",
                ),
            )
        } catch (t: Throwable) {
            // 已经取消了：进行中的调用随服务解绑抛出的异常只是连带结果，不算失败
            ensureActive()
            if (t is RemoteException || t is IOException) {
                // 重连后仍连不上特权服务（Shizuku 被停、进程被系统回收）：环境问题，下次扫描会重新连
                Timber.w(t, "ScanPipeline[$mode] transport failed via ${connection.transport.name}")
                val detail = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                send(ScanProgress.Failed("文件访问服务出错了，再扫一次试试（$detail）", t.javaClass.simpleName))
            } else {
                Timber.e(t, "ScanPipeline[$mode] failed")
                send(ScanProgress.Failed(t.message ?: "未知错误", t.javaClass.simpleName))
            }
        } finally {
            connection.transport.close()
        }
    }

    // ---- 一批目录 ----

    /** 一批目录比对出来的变更。[denied] 是读不了而跳过的，[dirs] 含它们；[unread] 里有文件没读出来 */
    private class Batch(
        val dirs: List<DirStat>,
        val denied: List<String>,
        val unread: Set<String>,
        val newImages: List<ImageEntity>,
        val changedImages: List<ImageEntity>,
        val reviveIds: List<Long>,
        val missingIds: List<Long>,
        val mimeFixes: List<MimeFix>,
        val at: Long,
    )

    private class MimeFix(val id: Long, val mime: String, val isAnimated: Boolean)

    /** 与库里的行比对，新增和变化的文件读文件头认格式与宽高；[verify] 时没变化的也核对一遍格式 */
    private suspend fun compare(connection: Connection, dirs: List<DirStat>, listings: List<DirListing>, verify: Boolean): Batch {
        val newFiles = ArrayList<FileInfo>()
        val changedFiles = ArrayList<FileInfo>()
        val unchanged = ArrayList<Pair<FileInfo, ImageDao.ScanRow>>()
        val reviveIds = ArrayList<Long>()
        val missingIds = ArrayList<Long>()
        val denied = ArrayList<String>()
        for (listing in listings) {
            val files = listing.files
            if (files == null) {
                denied += listing.dir
                continue
            }
            val diff = FileClassifier.classify(
                // 压缩、还原途中的临时文件不入库；空文件认不出格式，会让整个目录每次都重扫
                fsFiles = files.filterNot { it.size == 0L || it.name.endsWith(FileOpsImpl.TEMP_SUFFIX) },
                dbRows = imageDao.listScanRowsInPathRange("${listing.dir}/", "${listing.dir}0"),
                collectUnchanged = verify,
            )
            newFiles += diff.newFiles
            changedFiles += diff.changedFiles
            unchanged += diff.unchangedPairs
            reviveIds += diff.reviveIds
            missingIds += diff.missingIds
        }

        val files = newFiles + changedFiles + unchanged.map { it.first }
        val found = if (files.isEmpty()) emptyMap() else files.map { it.path }.let { paths -> paths.zip(connection.use { it.probe(paths) }).toMap() }
        val now = System.currentTimeMillis()
        val unread = HashSet<String>()
        fun images(from: List<FileInfo>): List<ImageEntity> = from.mapNotNull { file ->
            val image = found[file.path]
            if (image == null) {
                unread += file.path.substringBeforeLast('/')
                null
            } else {
                image.type?.let { buildEntity(file, it, image.width, image.height, now) }
            }
        }
        return Batch(
            dirs = dirs,
            denied = denied,
            newImages = images(newFiles),
            changedImages = images(changedFiles),
            unread = unread,
            reviveIds = reviveIds,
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
        // 读不了的目录、有文件没读出来的目录不记快照：下次再扫，不然没读出来的图会一直漏掉
        if (batch.unread.isNotEmpty()) Timber.w("ScanPipeline: files unreadable in ${batch.unread.size} dirs (e.g. ${batch.unread.first()}), rescanning next time")
        dirSnapshotDao.upsertAll(
            batch.dirs.filter { it.path !in batch.unread && it.path !in batch.denied }
                .map { DirSnapshotEntity(dirPath = it.path, mtime = it.mtimeMs, scannedAt = batch.at) },
        )
    }

    /** 路径结构：…/{source_type}/{三字符}/{filename} */
    private fun buildEntity(file: FileInfo, type: MagicBytesDetector.ImageType, width: Int, height: Int, now: Long): ImageEntity {
        val pathParts = file.path.split('/')
        val sourceType = pathParts.getOrNull(pathParts.size - 3) ?: "unknown"
        return ImageEntity(
            path = file.path,
            filename = file.name,
            parentDir = pathParts.getOrNull(pathParts.size - 2) ?: "unknown",
            sourceType = sourceType,
            cacheKey = file.name.removePrefix("Cache_"),
            // 同一张图的原图、预览图、缩略图共用家族键，入库时由触发器归到一起
            variantGroup = QqCachePaths.familyKey(file.path),
            // 先按自身大小，属于家族的由触发器改成整组合计
            variantBytes = file.size,
            size = file.size,
            mtime = file.lastModified,
            firstSeen = now,
            lastSeen = now,
            mime = type.mime,
            width = width,
            height = height,
            isAnimated = type.isAnimated,
            // QQ 缩略图不进图库，状态名沿用以前的
            status = if (sourceType == "chatthumb") "thumbnail_trash" else "active",
        )
    }

    companion object {
        /** 扫描的子目录 */
        val SOURCE_DIRS = listOf("chatimg", "chatraw", "chatthumb", "temp")

        /** 每批的目录数：一批一个事务，太小时间都花在提交上，太大占内存、长时间占住写锁 */
        private const val DIR_BATCH = 256

        /** 列文件、认图各比后一步最多超前这么多批 */
        private const val BATCHES_AHEAD = 1

        /** 单条 insert 语句的实体数 */
        private const val INSERT_CHUNK = 500

        /** 旧系统的 SQLite 一条语句最多 999 个参数 */
        private const val DB_VAR_LIMIT = 900

        /** 处理消失的目录时一个事务的目录数 */
        private const val VANISHED_DIR_TX_CHUNK = 256

        /** 少于这么多个目录消失时不用再确认 */
        private const val VANISH_FUSE_MIN_DIRS = 64
    }
}
