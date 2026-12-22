package com.xjw.qalbum.service.indexer.transport

import com.xjw.qalbum.domain.model.FileInfo
import kotlinx.coroutines.flow.Flow

/** 已连通服务但文件系统拒绝枚举；重建 Binder 不能恢复目录权限。 */
class DirectoryReadException(val path: String, val errno: Int) : RuntimeException(path)

/** 目录的轻量元信息（目录剪枝只需要 mtime） */
data class DirStat(
    val path: String,
    /** 整秒 ×1000 的毫秒值（与 stat %Y 精度一致，见 FileOpsImpl 的精度说明） */
    val mtimeMs: Long,
)

/**
 * [ScanTransport.listFiles] 里一个目录的结果。[files] 为 null 表示这个目录读不了（多半是权限不够：
 * Shizuku 读不了 QQ 只给自己开权限的目录），不能当成空目录，否则里面的图会全被标成 missing。
 */
class DirListing(val dir: String, val files: List<FileInfo>?)

/**
 * 扫描专用传输层：把「列目录 / 列文件 / 批量读文件头」从具体通道
 * （AIDL 特权服务 or shell 命令）中抽象出来。
 *
 * 与 [com.xjw.qalbum.access.FileAccessProvider] 的关系：后者服务于图片加载、
 * 删除等通用文件操作；ScanTransport 只为扫描管线服务，按扫描的批量访问
 * 模式设计接口，互不影响。
 */
interface ScanTransport {

    /** 传输通道名（日志/诊断用），如 aidl-root / shell-shizuku */
    val name: String

    /** 列出 [root] 的直接子目录（三字符索引目录层）；[root] 读不了抛 [DirectoryReadException]，不存在返回空 */
    suspend fun listSubdirs(root: String): List<DirStat>

    /**
     * 列出若干目录下深度 1 的普通文件，每个目录发射一个 [DirListing]（调用方控制每批目录数量）。
     * 读不了的目录发射 files == null，不抛异常：一个目录读不了不该让整场扫描失败。
     */
    fun listFiles(dirs: List<String>): Flow<DirListing>

    /**
     * 批量读取每个文件的前 [n] 字节做 magic bytes 识别。
     * 返回与 [paths] 等长的列表，不可读的文件对应 null。
     */
    suspend fun readHeaders(paths: List<String>, n: Int): List<ByteArray?>

    /**
     * 批量读图片宽高（只解析文件头、不解码）。返回与 [paths] 等长的列表，读不到的为 null。
     * 只有 AIDL 特权服务支持；shell 降级通道返回全 null（宽高记为 0，不影响扫描与清理）。
     */
    suspend fun readImageSizes(paths: List<String>): List<Pair<Int, Int>?> = paths.map { null }

    /** 是否支持 [readImageSizes]（只有 AIDL 特权服务支持） */
    val readsImageSizes: Boolean get() = false

    /** 读不了的目录会报错、不会当成空目录（只有 AIDL 特权服务分得出） */
    val reportsUnreadable: Boolean get() = false

    /** 释放底层资源（解绑 AIDL 服务等），幂等 */
    fun close()
}
