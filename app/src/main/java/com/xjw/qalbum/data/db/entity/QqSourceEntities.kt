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
    /** 不再使用，保留列以免迁移 */
    @ColumnInfo(name = "picture_count") val pictureCount: Int = 0,
)

@Entity(
    tableName = "qq_origins",
    foreignKeys = [ForeignKey(
        entity = QqSourceAccountEntity::class,
        parentColumns = ["account_key"], childColumns = ["account_key"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [
        Index("conversation_key"), Index("sender_key"),
        // 清理规则只读这个索引，不必逐条读出热门表情的几千条消息
        Index(value = ["family", "pic_type", "pic_sub_type", "chat_type", "message_time"]),
    ],
)
data class QqOriginEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "account_key") val accountKey: String,
    @ColumnInfo(name = "conversation_key") val conversationKey: String,
    @ColumnInfo(name = "conversation_name") val conversationName: String,
    @ColumnInfo(name = "chat_type") val chatType: Int,
    @ColumnInfo(name = "sender_key") val senderKey: String,
    @ColumnInfo(name = "sender_name") val senderName: String,
    @ColumnInfo(name = "member_name") val memberName: String,
    @ColumnInfo(name = "message_time") val messageTime: Long,
    val md5: String,
    /** 最近一次读到这条消息的时间；早于最近一次完整读取说明消息已删除 */
    @ColumnInfo(name = "seen_at", defaultValue = "0") val seenAt: Long = 0,
    /** 消息里的图片类型：1000 JPG、1001 PNG、2000 GIF 等，0 为没有 */
    @ColumnInfo(name = "pic_type", defaultValue = "0") val picType: Int = 0,
    /** 图片子类型：0 普通图片，1–5、7–15 为表情，-1 为没有 */
    @ColumnInfo(name = "pic_sub_type", defaultValue = "-1") val picSubType: Int = -1,
    /** 以「原图」发送 */
    @ColumnInfo(name = "sent_original", defaultValue = "0") val sentOriginal: Boolean = false,
    /** 这张图的家族键（见 QqCachePaths.md5Family），与 images.variant_group 相同，据此关联图片 */
    @ColumnInfo(name = "family") val family: Long? = null,
)

/** 一条消息的图片有多个 MD5 时，第一个之外的家族键 */
@Entity(
    tableName = "qq_origin_families",
    primaryKeys = ["family", "origin_id"],
    foreignKeys = [ForeignKey(
        entity = QqOriginEntity::class,
        parentColumns = ["id"], childColumns = ["origin_id"], onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("origin_id")],
)
data class QqOriginFamilyEntity(
    val family: Long,
    @ColumnInfo(name = "origin_id") val originId: String,
)

/** 消息里记的、推不出家族键的本地路径 */
@Entity(
    tableName = "qq_origin_paths",
    primaryKeys = ["path", "origin_id"],
    foreignKeys = [ForeignKey(
        entity = QqOriginEntity::class,
        parentColumns = ["id"], childColumns = ["origin_id"], onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("origin_id")],
)
data class QqOriginPathEntity(
    val path: String,
    @ColumnInfo(name = "origin_id") val originId: String,
)

@Entity(
    tableName = "image_qq_origins",
    primaryKeys = ["image_id", "origin_id"],
    foreignKeys = [
        ForeignKey(entity = ImageEntity::class, parentColumns = ["id"], childColumns = ["image_id"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = QqOriginEntity::class, parentColumns = ["id"], childColumns = ["origin_id"], onDelete = ForeignKey.CASCADE),
    ],
)
data class ImageQqOriginEntity(
    @ColumnInfo(name = "image_id") val imageId: Long,
    @ColumnInfo(name = "origin_id") val originId: String,
)

/** 来源分类：会话（[chatType]）或发送人。没标脏时，图片数与占用由触发器增量维护 */
@Entity(
    tableName = "qq_source_facets",
    foreignKeys = [ForeignKey(
        entity = QqSourceAccountEntity::class,
        parentColumns = ["account_key"], childColumns = ["account_key"], onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index(value = ["kind", "key"], unique = true), Index("account_key")],
)
data class QqSourceFacetCacheEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    // 0 会话，1 发送人
    val kind: Int,
    val key: String,
    val name: String,
    @ColumnInfo(name = "search_text") val searchText: String,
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

/** 图片与会话、发送人的去重关联，浏览、筛选与统计都查它；同一张图的上千条消息在每个组合里只留一行 */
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

/** 全部已关联图片的汇总。[dirty] 为真时停止增量维护，等待重建；[completeReadAt] 是最近一次完整读取的时间，0 为没有过 */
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
 * 读取位置：每个账号每张消息表读到的最大行号，下次只读之后的新消息。
 * [fullReadAt] 是最近一次从头读完的时间，超过一周再从头读一次，用来发现 QQ 里删掉的消息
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
