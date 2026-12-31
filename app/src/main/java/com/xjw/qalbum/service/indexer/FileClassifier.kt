package com.xjw.qalbum.service.indexer

import com.xjw.qalbum.data.db.dao.ImageDao.ScanRow
import com.xjw.qalbum.domain.model.FileInfo
import com.xjw.qalbum.domain.model.isSameFile

/** 一个目录里的文件与库里的行比对，分成新增、变化、复活、消失、未变 */
object FileClassifier {

    data class Result(
        val newFiles: List<FileInfo>,
        /** 大小或修改时间变了的 */
        val changedFiles: List<Pair<FileInfo, ScanRow>>,
        /** 以相同大小与时间重新出现的，读得了就只恢复状态 */
        val revivedFiles: List<Pair<FileInfo, ScanRow>>,
        /** 库里有、磁盘上已不存在的 */
        val missingIds: List<Long>,
        /** 没变化的，深度校验时核对格式 */
        val unchangedPairs: List<Pair<FileInfo, ScanRow>>,
    )

    /** [collectUnchanged]：深度校验时才需要未变化的 */
    fun classify(
        fsFiles: List<FileInfo>,
        dbRows: List<ScanRow>,
        collectUnchanged: Boolean = false,
    ): Result {
        val rowByPath = dbRows.associateBy { it.path }
        val newFiles = ArrayList<FileInfo>()
        val changedFiles = ArrayList<Pair<FileInfo, ScanRow>>()
        val revivedFiles = ArrayList<Pair<FileInfo, ScanRow>>()
        val unchangedPairs = if (collectUnchanged) ArrayList<Pair<FileInfo, ScanRow>>() else null

        val seenPaths = HashSet<String>(fsFiles.size * 2)
        for (f in fsFiles) {
            if (!seenPaths.add(f.path)) continue // 可能有重复项
            val row = rowByPath[f.path]
            when {
                row == null -> newFiles.add(f)
                // 正在移动的图，路径由文件操作占着，不能改写或重复插入
                row.status == STATUS_QUARANTINE_PENDING || row.status == STATUS_RESTORE_PENDING -> Unit
                !isSameFile(row.size, row.mtime, row.lastSeen, f.size, f.lastModified) -> changedFiles.add(f to row)
                row.status == STATUS_MISSING -> revivedFiles.add(f to row)
                else -> unchangedPairs?.add(f to row)
            }
        }

        // 只标记图库、缩略图与归档的图；正在移动的由文件操作日志处理
        val missingIds = dbRows.asSequence()
            .filter { (it.status == STATUS_ACTIVE || it.status == STATUS_THUMBNAIL || it.status == STATUS_ARCHIVED) && it.path !in seenPaths }
            .map { it.id }
            .toList()

        return Result(
            newFiles = newFiles,
            changedFiles = changedFiles,
            revivedFiles = revivedFiles,
            missingIds = missingIds,
            unchangedPairs = unchangedPairs.orEmpty(),
        )
    }

    private const val STATUS_ACTIVE = "active"
    private const val STATUS_THUMBNAIL = "thumbnail_trash"
    private const val STATUS_ARCHIVED = "archived"
    private const val STATUS_MISSING = "missing"
    private const val STATUS_QUARANTINE_PENDING = "quarantine_pending"
    private const val STATUS_RESTORE_PENDING = "restore_pending"
}
