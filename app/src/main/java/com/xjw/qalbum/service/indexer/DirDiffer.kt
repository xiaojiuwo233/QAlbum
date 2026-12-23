package com.xjw.qalbum.service.indexer

import com.xjw.qalbum.data.db.entity.DirSnapshotEntity
import com.xjw.qalbum.service.indexer.transport.DirStat

/**
 * 目录比对，挑出要扫描的目录：没有快照的、修改时间变了的，以及上次扫描时还在写入的（修改时间只精确到秒）。
 * 文件原地改写不更新目录时间，由全量扫描发现
 */
object DirDiffer {

    data class Result(
        val toScan: List<DirStat>,
        /** 有快照但磁盘上已消失的目录 */
        val deletedDirPaths: List<String>,
    )

    fun diff(
        fsDirs: List<DirStat>,
        snapshots: Collection<DirSnapshotEntity>,
        slackMs: Long = DEFAULT_SLACK_MS,
    ): Result {
        val snapByPath = snapshots.associateBy { it.dirPath }
        val toScan = fsDirs.filter { dir ->
            val snap = snapByPath[dir.path] ?: return@filter true
            dir.mtimeMs != snap.mtime || snap.mtime >= snap.scannedAt - slackMs
        }
        val fsPaths = fsDirs.mapTo(HashSet(fsDirs.size)) { it.path }
        val deleted = snapshots.asSequence()
            .filter { it.dirPath !in fsPaths }
            .map { it.dirPath }
            .toList()
        return Result(toScan = toScan, deletedDirPaths = deleted)
    }

    /** 修改时间只精确到秒，留出的余量 */
    const val DEFAULT_SLACK_MS = 2_000L
}
