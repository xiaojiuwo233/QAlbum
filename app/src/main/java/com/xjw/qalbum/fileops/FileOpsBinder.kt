package com.xjw.qalbum.fileops

import android.os.ParcelFileDescriptor

/** [IFileOps] 到 [FileOpsImpl] 的转发，Root 与 Shizuku 两种宿主共用；QQ 数据库只有 Root 读得到，由 Root 宿主补上 */
open class FileOpsBinder : IFileOps.Stub() {
    /** Root 宿主的生命周期由 libsu 管理，不用做什么；Shizuku 的见 [FileOpsUserService] */
    override fun destroy() = Unit

    override fun listSubdirs(root: String, offset: Int, limit: Int): Array<String> = FileOpsImpl.listSubdirs(root, offset, limit)
    override fun listFiles(dir: String, offset: Int, limit: Int): Array<String> = FileOpsImpl.listFiles(dir, offset, limit)
    override fun walkFiles(root: String, offset: Int, limit: Int): Array<String> = FileOpsImpl.walkFiles(root, offset, limit)
    override fun findFiles(dirs: Array<String>, prefixes: Array<String>): Array<String> = FileOpsImpl.findFiles(dirs, prefixes)
    override fun statFiles(paths: Array<String>): Array<String> = FileOpsImpl.statFiles(paths)

    override fun readHeaders(paths: Array<String>, n: Int): ByteArray = FileOpsImpl.readHeaders(paths, n)
    override fun readImageInfo(paths: Array<String>): IntArray = FileOpsImpl.readImageInfo(paths)
    override fun openRead(path: String): ParcelFileDescriptor? = FileOpsImpl.openRead(path)

    override fun deleteFiles(paths: Array<String>): BooleanArray = FileOpsImpl.deleteFiles(paths)
    override fun deleteFilesChecked(paths: Array<String>, stamps: Array<String>): BooleanArray = FileOpsImpl.deleteFilesChecked(paths, stamps)
    override fun moveFilesChecked(sources: Array<String>, targets: Array<String>, stamps: Array<String>): BooleanArray =
        FileOpsImpl.moveFilesChecked(sources, targets, stamps)
    override fun allowRenameInto(dir: String): Int = FileOpsImpl.allowRenameInto(dir)
    override fun replaceFileChecked(target: String, content: ParcelFileDescriptor, backup: String, stamp: String, mtimeMs: Long): Int =
        FileOpsImpl.replaceFileChecked(target, content, backup, stamp, mtimeMs)
    override fun restoreFileChecked(backup: String, target: String, stamp: String, mtimeMs: Long): Int =
        FileOpsImpl.restoreFileChecked(backup, target, stamp, mtimeMs)
    override fun writeFileChecked(target: String, content: ParcelFileDescriptor, mtimeMs: Long): Int =
        FileOpsImpl.writeFileChecked(target, content, mtimeMs)

    override fun pathStats(paths: Array<String>): LongArray = FileOpsImpl.pathStats(paths)
    override fun largestChildren(dir: String, limit: Int): Array<String> = FileOpsImpl.largestChildren(dir, limit)
    override fun clearQqCache(paths: Array<String>): LongArray = FileOpsImpl.clearQqCache(paths)

    override fun qqAccountCatalog(userId: Int): String = needsRoot()
    override fun qqDatabaseState(userId: Int, account: String): String = needsRoot()
    override fun openQqDatabaseRead(userId: Int, account: String, name: String): ParcelFileDescriptor? = needsRoot()
    override fun pinQqDatabase(userId: Int, account: String, name: String): Int = needsRoot()
    override fun unpinQqDatabase(handle: Int) = Unit
    override fun forceStopQq(userId: Int): Int = needsRoot()

    private fun needsRoot(): Nothing = error("QQ 图片来源需要 Root 权限")
}
