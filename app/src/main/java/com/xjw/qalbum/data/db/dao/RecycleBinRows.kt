package com.xjw.qalbum.data.db.dao

import androidx.room.ColumnInfo
import androidx.room.Embedded
import com.xjw.qalbum.data.db.entity.ImageEntity

/**
 * 回收站里的一组：一次删除的同一张图的各个版本。[image] 是最大的那个文件，[file] 是它在回收站里的位置，
 * [thumbnail] 是移入时生成的缩略图
 */
data class TrashUnit(
    @Embedded val image: ImageEntity,
    @ColumnInfo(name = "q_origin") val originalPath: String,
    @ColumnInfo(name = "q_group") val groupId: String?,
    @ColumnInfo(name = "q_reason") val reason: String,
    @ColumnInfo(name = "q_at") val quarantinedAt: Long,
    @ColumnInfo(name = "q_expires") val expiresAt: Long,
    @ColumnInfo(name = "q_file") val file: String,
    @ColumnInfo(name = "q_thumb") val thumbnail: String?,
    @ColumnInfo(name = "q_files") val files: Int,
    @ColumnInfo(name = "q_bytes") val bytes: Long,
)

/** 压缩前保留的原图：[image] 是压缩后的图片，[file] 是备份的位置 */
data class BackupUnit(
    @Embedded val image: ImageEntity,
    @ColumnInfo(name = "b_path") val originalPath: String,
    @ColumnInfo(name = "b_file") val file: String,
    @ColumnInfo(name = "b_created") val createdAt: Long,
    @ColumnInfo(name = "b_expires") val expiresAt: Long,
    @ColumnInfo(name = "b_size") val originalSize: Long,
    @ColumnInfo(name = "b_width") val originalWidth: Int,
    @ColumnInfo(name = "b_height") val originalHeight: Int,
)

/** 各删除原因的张数 */
data class TrashReasonRow(val reason: String, val count: Int)
