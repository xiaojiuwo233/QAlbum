package com.xjw.qalbum.domain.model

/** 文件信息 */
data class FileInfo(
    val path: String,
    val name: String,
    val size: Long,
    val lastModified: Long,
)
