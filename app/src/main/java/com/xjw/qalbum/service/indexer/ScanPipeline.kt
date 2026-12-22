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
import com.xjw.qalbum.service.indexer.transport.DirStat
import com.xjw.qalbum.service.indexer.transport.DirectoryReadException
import com.xjw.qalbum.service.indexer.transport.ScanTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.io.IOException

/** 扫描档位 */
enum class ScanMode {
    /** 增量：目录 mtime 剪枝，只扫有变化的目录 —— 日常路径，O(变化量) */
    INCREMENTAL,

    /** 全量：所有目录都做文件级 diff（可全库纠正 missing/幽灵），但只对新增/变化文件读文件头 */
    FULL,

    /** 深度校验：全量基础上对未变化文件也重读文件头，修正历史 mime/动图误判 */
    DEEP_VERIFY,
}

/**
 * 扫描管线 —— 三档共用一条实现。
 *
 * 流程：
 * 1. 枚举目录层（~1.6w 个三字符目录），与 [DirSnapshotEntity] 快照做 [DirDiffer] 剪枝；
 * 2. 消失目录：行转 missing、快照删除；
 * 3. 需要扫描的目录按批处理：枚举文件 → 按目录范围查 DB 行 → [FileClassifier]
 *    四分类 → 仅对新增/变化读文件头识别 → **一个事务**提交行变更 + 目录快照。
 *
 * 性能/安全特性：
 * - 任何阶段都不持有全库文件列表或全表行快照，峰值内存 O(单批)；
 * - 快照与行变更同事务提交：扫描中断后未提交目录下次自然重扫，幂等；
 * - 不再有每次扫描全表刷 last_seen / markThumbnailsAsTrash 的写放大；
 * - 读不了的目录（访问方式没有权限）跳过、索引原样保留，只有一个也读不了时才整场失败。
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

    /** 进程级互斥：定时 Worker 增量与手动扫描可能并发触发，串行化避免重复插入 */
    private val scanMutex = Mutex()

    fun scan(chatpicRoot: String, mode: ScanMode): Flow<ScanProgress> = channelFlow {
        scanMutex.withLock { runScan(chatpicRoot, mode) }
    }

    private suspend fun ProducerScope<ScanProgress>.runScan(
        chatpicRoot: String,
        mode: ScanMode,
    ) {
        val startedAt = System.currentTimeMillis()
        // 双保险规范化（落盘侧 setChatpicPath 已规范化，这里兜历史坏值/其他调用路径）：
        // 末尾 '/' 会让拼出的 path 带双斜杠，与库中已有单斜杠 path 全部不匹配，
        // 200w 行会被判为新增全量重复插入且旧行永久脱离扫描范围
        val root = chatpicRoot.trim().trimEnd('/')
        if (root.isBlank()) {
            send(ScanProgress.Failed("图片目录为空，先在「设置 → 扫描」里填写", "no_path"))
            return
        }
        val initialTransport = openTransport()
        if (initialTransport == null) {
            send(ScanProgress.Failed("文件访问未就绪，先在「设置 → 文件访问」里授权", "no_access"))
            return
        }
        // var：传输瞬时故障时重建热切换（见 retrying），finally 关闭的是最新通道
        var transport: ScanTransport = initialTransport

        /**
         * 传输瞬时故障（binder 死亡/超时、shell 进程被杀）：重建传输（优先回到 AIDL）把这一步重做一次，
         * 仍失败才让整场失败。目录读不了（[DirectoryReadException]）换个连接也一样，不重试。
         */
        suspend fun <T> retrying(step: suspend (ScanTransport) -> T): T = try {
            step(transport)
        } catch (e: Exception) {
            if (e !is RemoteException && e !is IOException) throw e
            // 已经取消了就不再重连（连接多半正是因为取消、解绑才断的）
            ensureActive()
            transport = rebuildTransport(transport, e)
            step(transport)
        }

        try {
            // ---- Step 1: 目录层枚举 ----
            send(ScanProgress.Enumerating(0))
            val fsDirs = ArrayList<DirStat>(4096)
            // 读不了的来源目录（如 Shizuku 读不了 QQ 只给自己开权限的目录）先跳过，读得了的照常扫
            val deniedSources = LinkedHashMap<String, DirectoryReadException>()
            for (src in SOURCE_DIRS) {
                val dir = "$root/$src"
                try {
                    fsDirs += retrying { it.listSubdirs(dir) }
                } catch (e: DirectoryReadException) {
                    deniedSources[dir] = e
                }
                send(ScanProgress.Enumerating(fsDirs.size))
            }
            // 一个目录也没列到又有读不了的：整场按没有权限失败（见下面的 catch）
            deniedSources.values.firstOrNull()?.let { if (fsDirs.isEmpty()) throw it }

            // ---- Step 2: 目录级 diff（快照按当前根路径隔离） ----
            val rootPrefix = "$root/"
            // 跳过的来源目录不参与比对：它下面的目录不能算「消失」，索引与快照原样保留
            val deniedPrefixes = deniedSources.keys.map { "$it/" }
            val snapshots = dirSnapshotDao.listAll().filter { snapshot ->
                snapshot.dirPath.startsWith(rootPrefix) && deniedPrefixes.none { snapshot.dirPath.startsWith(it) }
            }

            // 枚举结果为空 ≠ 目录真消失：传输层对「不可访问」与「空目录」都返回空列表
            // （存储未挂载、特权进程 namespace 缺 /storage、路径配错均命中）。直接往下走
            // 会把全部快照判为消失目录、全库 active 行误标 missing。先做根目录存在性
            // 校验区分场景，不可判定时中止本轮并保留快照与索引。
            if (fsDirs.isEmpty()) {
                val rootChildren = retrying { it.listSubdirs(root) }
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
                    // else：源目录存在但尚无内容且无历史快照 —— 正常空库，继续走完 Done(0)
                }
            }
            val dirDiff = DirDiffer.diff(fsDirs, snapshots)
            val toScan = if (mode == ScanMode.INCREMENTAL) dirDiff.toScan else fsDirs

            // ---- Step 3: 消失目录 → 行转 missing + 快照删除 ----
            if (dirDiff.deletedDirPaths.isNotEmpty()) {
                // 大半目录同时「消失」：QQ 重装过、清过缓存时是真的，列举出了岔子时不是。再列一遍，还是没有才算数，
                // 否则中止并保留快照，不冒全库误标 missing 的风险；小规模真实删除不受影响。
                // shell 通道分不出「读不了」和「空目录」，列几遍都一样，一律中止。
                val vanished = dirDiff.deletedDirPaths.size
                if (vanished >= VANISH_FUSE_MIN_DIRS && vanished * 2 > snapshots.size) {
                    val gone = dirDiff.deletedDirPaths.toHashSet()
                    val back = SOURCE_DIRS.map { "$root/$it" }.filterNot { it in deniedSources }
                        .any { dir -> retrying { it.listSubdirs(dir) }.any { it.path in gone } }
                    if (back || !transport.reportsUnreadable) {
                        send(
                            ScanProgress.Failed(
                                "$vanished/${snapshots.size} 个目录这次读不到，已中止扫描（索引未改动）",
                                "vanished",
                            ),
                        )
                        return
                    }
                }
                // 分块提交：块内行变更与快照删除原子一致（中断可自愈），块间释放写锁 ——
                // 消失目录可达 1.6w 个 × path 范围 UPDATE，单事务会持写锁分钟级、WAL 膨胀数百 MB
                for (chunk in dirDiff.deletedDirPaths.chunked(VANISHED_DIR_TX_CHUNK)) {
                    db.withTransaction {
                        for (dir in chunk) {
                            imageDao.markMissingInPathRange("$dir/", "${dir}0", startedAt)
                        }
                        dirSnapshotDao.deleteByPaths(chunk)
                    }
                    send(ScanProgress.Enumerating(fsDirs.size)) // 心跳：让 UI 感知长回收仍在推进
                }
                Timber.i("ScanPipeline: ${dirDiff.deletedDirPaths.size} dirs vanished, rows marked missing")
            }

            // ---- Step 4: 分批扫描目录 ----
            val deepVerify = mode == ScanMode.DEEP_VERIFY
            var processedDirs = 0
            var updatedFiles = 0
            var missingFiles = 0
            val deniedDirs = ArrayList<String>()
            if (toScan.isNotEmpty()) {
                send(ScanProgress.Indexing(0, toScan.size))
                for (dirBatch in toScan.chunked(DIR_BATCH)) {
                    // 批事务未提交即失败，重试幂等
                    val r = retrying { processDirBatch(it, dirBatch, deepVerify, startedAt) }
                    updatedFiles += r.updated
                    missingFiles += r.missing
                    deniedDirs += r.denied
                    processedDirs += dirBatch.size
                    send(ScanProgress.Indexing(processedDirs, toScan.size))
                }
            }

            val skipped = deniedSources.size + deniedDirs.size
            if (skipped > 0) {
                Timber.w(
                    "ScanPipeline[$mode]: $skipped dirs unreadable via ${transport.name}, skipped with index kept " +
                        "(e.g. ${deniedSources.keys.firstOrNull() ?: deniedDirs.first()})",
                )
            }
            Timber.i(
                "ScanPipeline[$mode] done via ${transport.name}: dirs=${fsDirs.size} " +
                    "scanned=${toScan.size} pruned=${fsDirs.size - toScan.size} " +
                    "updated=$updatedFiles missing=$missingFiles skipped=$skipped " +
                    "in ${System.currentTimeMillis() - startedAt}ms",
            )
            runCatching { afterScan() }.onFailure { Timber.w(it, "ScanPipeline: after-scan maintenance failed") }
            send(ScanProgress.Done(updatedFiles, skipped))
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: DirectoryReadException) {
            // 当前访问方式读不了图片目录：要用户换方式的环境问题，界面与扫描统计里都有，不当成程序错误上报
            Timber.w(e, "ScanPipeline[$mode] directory access failed via ${transport.name}")
            val denied = e.errno == OsConstants.EACCES || e.errno == OsConstants.EPERM
            send(
                ScanProgress.Failed(
                    if (denied) "当前访问方式没有图片目录的读取权限，请在「设置 → 文件访问」更换方式：${e.path}"
                    else "读取图片目录失败（errno=${e.errno}）：${e.path}",
                    if (denied) "permission_denied" else "directory_io",
                ),
            )
        } catch (t: Throwable) {
            // 已经取消了（Worker 被系统停掉、用户点了取消）：进行中的 binder 调用随服务解绑抛出的异常
            // 只是收尾的连带结果，按取消处理，不算失败
            ensureActive()
            if (t is RemoteException || t is IOException) {
                // 重建后仍连不上特权服务（Shizuku 被停、进程被系统回收）：环境问题，下次扫描会重新连
                Timber.w(t, "ScanPipeline[$mode] transport failed via ${transport.name}")
                val detail = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                send(ScanProgress.Failed("文件访问服务出错了，再扫一次试试（$detail）", t.javaClass.simpleName))
            } else {
                Timber.e(t, "ScanPipeline[$mode] failed")
                send(ScanProgress.Failed(t.message ?: "未知错误", t.javaClass.simpleName))
            }
        } finally {
            transport.close()
        }
    }

    /** 传输故障后的重建：关闭旧通道再重新打开（会先重试 AIDL 绑定），重建失败原样抛出触发整场失败 */
    private suspend fun rebuildTransport(old: ScanTransport, cause: Exception): ScanTransport {
        Timber.w(cause, "ScanPipeline: transport failure, rebuilding to retry")
        old.close()
        return openTransport() ?: throw cause
    }

    // ---- 单批目录处理 ----

    /** [denied]：读不了而跳过的目录 */
    private data class BatchResult(val updated: Int, val missing: Int, val denied: List<String>)

    private suspend fun processDirBatch(
        transport: ScanTransport,
        dirBatch: List<DirStat>,
        deepVerify: Boolean,
        scanStart: Long,
    ): BatchResult {
        // 1. 枚举批内每个目录的文件
        val filesByDir = HashMap<String, List<FileInfo>>(dirBatch.size * 2)
        val denied = ArrayList<String>()
        transport.listFiles(dirBatch.map { it.path }).collect { listing ->
            val files = listing.files
            if (files == null) {
                denied += listing.dir
            } else {
                // 原图压缩 / 还原途中的临时文件不入库；空文件读不出文件头，会让整个目录每次都重扫
                filesByDir[listing.dir] = files.filterNot { it.size == 0L || it.name.endsWith(FileOpsImpl.TEMP_SUFFIX) }
            }
        }
        // 读不了的目录不比对（不标 missing）也不写快照（下次再试），索引原样保留
        val dirs = if (denied.isEmpty()) dirBatch else dirBatch.filter { it.path !in denied }

        // 2. 逐目录与 DB 行做 diff（path 索引范围查询，只装载本批行）
        val newFiles = ArrayList<FileInfo>()
        val changedFiles = ArrayList<FileInfo>()
        val reviveIds = ArrayList<Long>()
        val retireTerminalIds = ArrayList<Long>()
        val missingIds = ArrayList<Long>()
        val unchangedPairs = ArrayList<Pair<FileInfo, ImageDao.ScanRow>>()
        for (dir in dirs) {
            val rows = imageDao.listScanRowsInPathRange("${dir.path}/", "${dir.path}0")
            val cls = FileClassifier.classify(
                fsFiles = filesByDir[dir.path].orEmpty(),
                dbRows = rows,
                collectUnchanged = deepVerify,
            )
            newFiles += cls.newFiles
            changedFiles += cls.changedFiles
            reviveIds += cls.reviveIds
            retireTerminalIds += cls.retireTerminalIds
            missingIds += cls.missingIds
            if (deepVerify) unchangedPairs += cls.unchangedPairs
        }

        // 3. 仅对需要的文件读 header 识别
        val now = System.currentTimeMillis()
        val headerFailedDirs = HashSet<String>()
        val newEntities = detectAndBuild(transport, newFiles, now, headerFailedDirs)
        val changedEntities = detectAndBuild(transport, changedFiles, now, headerFailedDirs)
        val mimeFixes = verifyMime(transport, unchangedPairs)
        if (headerFailedDirs.isNotEmpty()) {
            Timber.w(
                "ScanPipeline: header read failed for files in ${headerFailedDirs.size} dirs " +
                    "(e.g. ${headerFailedDirs.first()}), snapshots withheld for rescan",
            )
        }

        // 4. 行变更 + 本批目录快照原子提交（崩溃安全：未提交目录下次重扫）
        db.withTransaction {
            retireTerminalIds.chunked(DB_VAR_LIMIT).forEach { imageDao.retireTerminalPaths(it) }
            // 带后缀的别名（Cache_xxx.png 等）与同名缓存文件同一家族，来源触发器插入时按家族键一起关联
            newEntities.chunked(INSERT_CHUNK).forEach { imageDao.insertAll(it) }
            if (changedEntities.isNotEmpty()) imageDao.updateBatchFromScan(changedEntities)
            reviveIds.chunked(DB_VAR_LIMIT).forEach { imageDao.reviveByIds(it) }
            missingIds.chunked(DB_VAR_LIMIT).forEach { imageDao.markMissingByIds(it, scanStart) }
            for (fix in mimeFixes) {
                imageDao.fixMimeType(fix.id, fix.mime, fix.isAnimated)
            }
            // 存在 header 读失败文件的目录本轮不写快照：下次增量自然重扫补回，
            // 否则瞬时读失败的新增/变化文件会被目录剪枝永久漏掉
            dirSnapshotDao.upsertAll(
                dirs.filter { it.path !in headerFailedDirs }
                    .map { DirSnapshotEntity(dirPath = it.path, mtime = it.mtimeMs, scannedAt = now) },
            )
        }
        return BatchResult(
            updated = newEntities.size + changedEntities.size + mimeFixes.size,
            missing = missingIds.size,
            denied = denied,
        )
    }

    /**
     * 批量读 header → magic bytes 识别 → 构造 entity。
     *
     * 两种「跳过」必须区分：header 为 null 是读取失败（瞬时 IO/权限/翻页间隙被删），
     * 记入 [failedDirs] 让所在目录本轮不写快照、下次重扫补回；识别返回 null 才是
     * 「确认非图片」，静默跳过且快照照常提交。
     */
    private suspend fun detectAndBuild(
        transport: ScanTransport,
        files: List<FileInfo>,
        now: Long,
        failedDirs: MutableSet<String>,
    ): List<ImageEntity> {
        if (files.isEmpty()) return emptyList()
        val headers = transport.readHeaders(files.map { it.path }, HEADER_BYTES)
        val out = ArrayList<ImageEntity>(files.size)
        for (i in files.indices) {
            val header = headers[i]
            if (header == null) {
                failedDirs.add(files[i].path.substringBeforeLast('/'))
                continue
            }
            val type = MagicBytesDetector.detect(header, header.size) ?: continue
            out.add(buildEntity(files[i], type, now))
        }
        if (out.isEmpty()) return out
        // 宽高只读文件头（特权进程内解析），读不到记 0；只是附加信息，失败不影响入库
        val sizes = try {
            transport.readImageSizes(out.map { it.path })
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Timber.w(e, "ScanPipeline: read image sizes failed, keep 0")
            emptyList()
        }
        return out.mapIndexed { i, entity ->
            sizes.getOrNull(i)?.let { (w, h) -> entity.copy(width = w, height = h) } ?: entity
        }
    }

    private data class MimeFix(val id: Long, val mime: String, val isAnimated: Boolean)

    /** 深度校验：复核未变化文件的 mime/动图标记，仅修正不一致的行 */
    private suspend fun verifyMime(
        transport: ScanTransport,
        pairs: List<Pair<FileInfo, ImageDao.ScanRow>>,
    ): List<MimeFix> {
        if (pairs.isEmpty()) return emptyList()
        val headers = transport.readHeaders(pairs.map { it.first.path }, HEADER_BYTES)
        val fixes = ArrayList<MimeFix>()
        for (i in pairs.indices) {
            val header = headers[i] ?: continue
            val type = MagicBytesDetector.detect(header, header.size) ?: continue
            val row = pairs[i].second
            if (type.mime != row.mime || type.isAnimated != row.isAnimated) {
                fixes.add(MimeFix(row.id, type.mime, type.isAnimated))
            }
        }
        return fixes
    }

    /** 用 FileInfo + 识别结果构造 ImageEntity（路径结构：…/{source_type}/{三字符}/{filename}） */
    private fun buildEntity(
        file: FileInfo,
        type: MagicBytesDetector.ImageType,
        now: Long,
    ): ImageEntity {
        val pathParts = file.path.split('/')
        val sourceType = pathParts.getOrNull(pathParts.size - 3) ?: "unknown"
        val parentDir = pathParts.getOrNull(pathParts.size - 2) ?: "unknown"
        val cacheKey = file.name.removePrefix("Cache_")

        return ImageEntity(
            path = file.path,
            filename = file.name,
            parentDir = parentDir,
            sourceType = sourceType,
            cacheKey = cacheKey,
            // 同一张 QQ 图片的原图 / 预览图 / 缩略图共用家族键，入库即由触发器归入同一家族
            variantGroup = QqCachePaths.familyKey(file.path),
            // 合并显示时的大小：先按自身大小，属于家族的由触发器改成整组合计
            variantBytes = file.size,
            size = file.size,
            mtime = file.lastModified,
            firstSeen = now,
            lastSeen = now,
            mime = type.mime,
            width = 0, // 宽高随后由 readImageSizes 读文件头补上
            height = 0,
            isAnimated = type.isAnimated,
            // chatthumb 沿用历史状态名 thumbnail_trash：不进图库时间线，在缩略图页与来源页管理。
            status = if (sourceType == "chatthumb") "thumbnail_trash" else "active",
        )
    }

    companion object {
        /** 扫描的子目录，按优先级排列 */
        val SOURCE_DIRS = listOf("chatimg", "chatraw", "chatthumb", "temp")

        /** 每批处理的目录数（决定峰值内存与事务大小：~64 目录 × 平均几百文件） */
        private const val DIR_BATCH = 64

        /** 单条 insert 语句的实体数 */
        private const val INSERT_CHUNK = 500

        /** SQLite 单语句变量上限（999）下的安全分批大小 */
        private const val DB_VAR_LIMIT = 900

        /** 消失目录回收的单事务目录数：块内行+快照原子一致，块间释放写锁并发心跳 */
        private const val VANISHED_DIR_TX_CHUNK = 256

        /** 消失目录熔断下限：低于该数的真实删除不触发比例熔断，正常回收 */
        private const val VANISH_FUSE_MIN_DIRS = 64

        /** magic bytes 检测读取的头部字节数（覆盖 JPEG/PNG/GIF/WebP-VP8X/HEIC 判定与 ftyp 兼容 brand 窗口） */
        private const val HEADER_BYTES = 32
    }
}
