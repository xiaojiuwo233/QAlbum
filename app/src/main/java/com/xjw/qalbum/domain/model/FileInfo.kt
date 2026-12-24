package com.xjw.qalbum.domain.model

/** 文件信息 */
data class FileInfo(
    val path: String,
    val name: String,
    val size: Long,
    val lastModified: Long,
)

/**
 * 磁盘上的文件还是不是库里记的那个。直接访问设不了修改时间，应用写回的文件时间在库里的时间与最后看到它之间，也算同一个；
 * QQ 重新下载的会更晚
 */
fun isSameFile(size: Long, mtime: Long, lastSeen: Long, diskSize: Long, diskMtime: Long): Boolean =
    size == diskSize && (mtime == diskMtime || diskMtime in mtime..lastSeen)
