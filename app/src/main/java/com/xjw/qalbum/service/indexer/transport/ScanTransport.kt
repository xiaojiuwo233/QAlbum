package com.xjw.qalbum.service.indexer.transport

import com.xjw.qalbum.domain.model.FileInfo
import com.xjw.qalbum.service.indexer.MagicBytesDetector

/** 服务连得上，但目录不让读；重新连接也没用 */
class DirectoryReadException(val path: String, val errno: Int) : RuntimeException(path)

/** 目录与它的修改时间（毫秒，精度到秒） */
data class DirStat(val path: String, val mtimeMs: Long)

/** 一个目录里的文件。[files] 为 null 表示读不了，不能当成空目录，否则里面的图会全被标成 missing */
class DirListing(val dir: String, val files: List<FileInfo>?)

/** 从文件头认出的图片：[type] 为 null 时不是图片，宽高读不到为 0 */
class ImageProbe(val type: MagicBytesDetector.ImageType?, val width: Int, val height: Int)

/** 扫描读文件的通道：特权服务（[AidlScanTransport]），连不上时用 shell 命令（[ShellScanTransport]） */
interface ScanTransport {

    /** 写日志用的名字，如 aidl-root */
    val name: String

    /** [root] 的直接子目录；读不了抛 [DirectoryReadException]，不存在返回空 */
    suspend fun listSubdirs(root: String): List<DirStat>

    /** [dirs] 各自的文件，顺序对应 */
    suspend fun listFiles(dirs: List<String>): List<DirListing>

    /** 认图片，顺序对应；读不了的为 null */
    suspend fun probe(paths: List<String>): List<ImageProbe?>

    /** [probe] 读不读得出宽高 */
    val readsImageSizes: Boolean get() = false

    /** 分不分得出读不了的目录和空目录 */
    val reportsUnreadable: Boolean get() = false

    /** 释放连接，可重复调用 */
    fun close()
}
