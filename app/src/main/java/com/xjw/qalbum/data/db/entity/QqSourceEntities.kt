package com.xjw.qalbum.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "qq_source_accounts")
data class QqSourceAccountEntity(
    @PrimaryKey @ColumnInfo(name = "account_key") val accountKey: String,
    @ColumnInfo(name = "display_name") val displayName: String,
    @ColumnInfo(name = "imported_at") val importedAt: Long,
)

/** 消息里的一张图。会话与发送人是 [QqSourceFacetEntity] 的编号，名称只存在那里 */
@Entity(
    tableName = "qq_origins",
    indices = [
        Index("message_key", unique = true),
        Index("sender_id"),
        // 按图片找消息与清理规则都只读这个索引，不必逐条读出热门表情的几千条消息
        Index(value = ["family", "pic_type", "pic_sub_type", "chat_type", "message_time", "conversation_id", "sender_id"]),
    ],
)
data class QqOriginEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** 由账号、消息与图片算出（见 messageKey），重复读取时据此认出同一条 */
    @ColumnInfo(name = "message_key") val messageKey: Long,
    @ColumnInfo(name = "conversation_id") val conversationId: Long,
    @ColumnInfo(name = "sender_id") val senderId: Long,
    @ColumnInfo(name = "chat_type") val chatType: Int,
    @ColumnInfo(name = "message_time") val messageTime: Long,
    /** 最近一次读到这条消息的时间；早于最近一次完整读取说明消息已删除 */
    @ColumnInfo(name = "seen_at") val seenAt: Long = 0,
    /** 消息里的图片类型：1000 JPG、1001 PNG、2000 GIF 等，0 为没有 */
    @ColumnInfo(name = "pic_type") val picType: Int = 0,
    /** 图片子类型：0 普通图片，1–5、7–15 为表情，-1 为没有 */
    @ColumnInfo(name = "pic_sub_type") val picSubType: Int = -1,
    /** 以「原图」发送 */
    @ColumnInfo(name = "sent_original") val sentOriginal: Boolean = false,
    /** 这张图的家族键（见 QqCachePaths.md5Family），与 images.variant_group 相同，据此找到图片 */
    val family: Long?,
)

/** 一条消息的图片有多个 MD5 时，第一个之外的家族键 */
@Entity(tableName = "qq_origin_families", primaryKeys = ["family", "origin_id"], indices = [Index("origin_id")])
data class QqOriginFamilyEntity(
    val family: Long,
    @ColumnInfo(name = "origin_id") val originId: Long,
)

/** 消息里记的、推不出家族键的本地路径 */
@Entity(tableName = "qq_origin_paths", primaryKeys = ["path", "origin_id"], indices = [Index("origin_id")])
data class QqOriginPathEntity(
    val path: String,
    @ColumnInfo(name = "origin_id") val originId: Long,
)

/** 聊天来源里的会话（[chatType]）或发送人，消息按编号引用。没标脏时，图片数与占用由触发器增量维护 */
@Entity(tableName = "qq_source_facets", indices = [Index(value = ["kind", "key"], unique = true)])
data class QqSourceFacetEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    // 0 会话，1 发送人
    val kind: Int,
    /** 由账号与 QQ 里的标识算出，清除索引后重新读取也不变 */
    val key: String,
    val name: String,
    @ColumnInfo(name = "account_key") val accountKey: String,
    // 1 私聊，2 群聊，3 转发的聊天记录；发送人为 0
    @ColumnInfo(name = "chat_type") val chatType: Int = 0,
    // 图片与 QQ 缩略图分开统计，各自按图片去重
    @ColumnInfo(name = "image_count") val imageCount: Int = 0,
    @ColumnInfo(name = "image_bytes") val imageBytes: Long = 0,
    @ColumnInfo(name = "thumb_count") val thumbCount: Int = 0,
    @ColumnInfo(name = "thumb_bytes") val thumbBytes: Long = 0,
    @ColumnInfo(name = "latest_time") val latestTime: Long = 0,
)

/** 图片出现过的会话与发送人，浏览、筛选与统计都查它；同一张图的上千条消息在每个组合里只留一行 */
@Entity(
    tableName = "qq_image_contexts",
    primaryKeys = ["image_id", "conversation_id", "sender_id"],
    indices = [
        Index(value = ["conversation_id", "sender_id", "image_id"]),
        Index(value = ["sender_id", "conversation_id", "image_id"]),
    ],
)
data class QqImageContextEntity(
    @ColumnInfo(name = "image_id") val imageId: Long,
    @ColumnInfo(name = "conversation_id") val conversationId: Long,
    @ColumnInfo(name = "sender_id") val senderId: Long,
)

/** 成员在会话里的群名片，成员筛选用 */
@Entity(tableName = "qq_source_members", primaryKeys = ["conversation_id", "sender_id"])
data class QqSourceMemberEntity(
    @ColumnInfo(name = "conversation_id") val conversationId: Long,
    @ColumnInfo(name = "sender_id") val senderId: Long,
    val card: String,
    @ColumnInfo(name = "latest_time") val latestTime: Long,
)

/** 全部已关联图片的汇总。[dirty] 为真时停止增量维护，等待重算；[completeReadAt] 是最近一次完整读取的时间，0 为没有过 */
@Entity(tableName = "qq_source_cache")
data class QqSourceCacheEntity(
    @PrimaryKey val id: Int = 1,
    val dirty: Boolean = true,
    @ColumnInfo(name = "image_count") val imageCount: Int = 0,
    @ColumnInfo(name = "image_bytes") val imageBytes: Long = 0,
    @ColumnInfo(name = "thumb_count") val thumbCount: Int = 0,
    @ColumnInfo(name = "thumb_bytes") val thumbBytes: Long = 0,
    @ColumnInfo(name = "complete_read_at", defaultValue = "0") val completeReadAt: Long = 0,
)

/** 自动归档名单：这个会话（可限定一个成员）或这个发送人以后的新图也归档。键为空表示不限；清除来源索引不影响名单 */
@Entity(tableName = "qq_auto_archive", primaryKeys = ["conversation_key", "sender_key"])
data class QqAutoArchiveEntity(
    @ColumnInfo(name = "conversation_key") val conversationKey: String,
    @ColumnInfo(name = "sender_key") val senderKey: String,
    val label: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
)

/**
 * 每个账号每张消息表的读取位置。新消息的行号不一定递增，增量读取时也补查 [maxRowid] 以内、
 * 从上次完整读取（[fullReadAt]，毫秒）前一天开始发出的消息。超过一周从头读一次，发现 QQ 里删掉的消息
 */
@Entity(
    tableName = "qq_read_marks",
    primaryKeys = ["account_key", "table_name"],
    foreignKeys = [ForeignKey(
        entity = QqSourceAccountEntity::class,
        parentColumns = ["account_key"], childColumns = ["account_key"], onDelete = ForeignKey.CASCADE,
    )],
)
data class QqReadMarkEntity(
    @ColumnInfo(name = "account_key") val accountKey: String,
    @ColumnInfo(name = "table_name") val tableName: String,
    @ColumnInfo(name = "max_rowid") val maxRowid: Long,
    @ColumnInfo(name = "full_read_at") val fullReadAt: Long,
)

/**
 * 发送图片缓存的核对结果（见 QqSentPreviewLinker）。[rawPath] 是同一次发送的原图，为 null 表示不是这种文件；
 * [size] 变了就重新核对
 */
@Entity(tableName = "qq_preview_checks")
data class QqPreviewCheckEntity(
    @PrimaryKey val path: String,
    val size: Long,
    @ColumnInfo(name = "raw_path") val rawPath: String?,
    @ColumnInfo(name = "checked_at") val checkedAt: Long,
)
