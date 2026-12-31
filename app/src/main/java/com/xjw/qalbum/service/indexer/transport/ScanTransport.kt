package com.xjw.qalbum.service.indexer.transport

import android.system.OsConstants
import com.xjw.qalbum.domain.model.FileInfo
import com.xjw.qalbum.service.indexer.MagicBytesDetector

/** 服务正常但目录不让读，重连也没用 */
class DirectoryReadException(val path: String, val errno: Int) : RuntimeException(path) {
    val denied: Boolean get() = isDenied(errno)
}

/** 没有权限；其他错误可能只是一时的 */
internal fun isDenied(errno: Int): Boolean = errno == OsConstants.EACCES || errno == OsConstants.EPERM

/** 目录与它的修改时间（毫秒，精度到秒） */
data class DirStat(val path: String, val mtimeMs: Long)

/** [files] 为 null 表示读不了，不能当成空目录；[denied] 指因为没有权限 */
class DirListing(val dir: String, val files: List<FileInfo>?, val denied: Boolean = false)

/** [type] 为 null 时不是图片；宽高读不到为 0 */
class ImageProbe(val type: MagicBytesDetector.ImageType?, val width: Int, val height: Int)

/** 扫描读文件的通道：优先用特权服务，连不上时用 shell 命令 */
interface ScanTransport {

    /** 日志里的名字，如 aidl-root */
    val name: String

    /** [root] 的直接子目录，不存在时为空；读不了时抛 [DirectoryReadException] */
    suspend fun listSubdirs(root: String): List<DirStat>

    /** [dirs] 各自的文件，顺序对应 */
    suspend fun listFiles(dirs: List<String>): List<DirListing>

    /** 认图片，顺序对应，读不了的为 null */
    suspend fun probe(paths: List<String>): List<ImageProbe?>

    /** 能不能读出宽高 */
    val readsImageSizes: Boolean get() = false

    /** 能不能区分读不了的目录与空目录 */
    val reportsUnreadable: Boolean get() = false

    /** 释放连接，可重复调用 */
    fun close()
}
