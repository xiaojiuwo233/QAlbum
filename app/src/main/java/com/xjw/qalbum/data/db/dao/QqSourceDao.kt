package com.xjw.qalbum.data.db.dao

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Upsert
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import com.xjw.qalbum.data.db.entity.QqAutoArchiveEntity
import com.xjw.qalbum.data.db.entity.QqOriginEntity
import com.xjw.qalbum.data.db.entity.QqOriginFamilyEntity
import com.xjw.qalbum.data.db.entity.QqOriginPathEntity
import com.xjw.qalbum.data.db.entity.QqPreviewCheckEntity
import com.xjw.qalbum.data.db.entity.QqReadMarkEntity
import com.xjw.qalbum.data.db.entity.QqSourceAccountEntity
import com.xjw.qalbum.data.db.entity.QqSourceFacetEntity
import com.xjw.qalbum.data.db.entity.QqSourceMemberEntity
import com.xjw.qalbum.data.paging.gridQuery
import com.xjw.qalbum.domain.model.SourceSort
import kotlinx.coroutines.flow.Flow

/** 来源分类（会话或发送人）及其统计，张数按图片去重。[chatType]：1 私聊、2 群聊、3 转发记录，发送人为 0 */
data class QqSourceFacet(
    val id: Long,
    val key: String,
    val name: String,
    val alias: String,
    val count: Int,
    val bytes: Long,
    val thumbCount: Int,
    val thumbBytes: Long,
    val chatType: Int,
    val latestTime: Long,
    val accountName: String,
) {
    val totalBytes: Long get() = bytes + thumbBytes
    val totalCount: Int get() = count + thumbCount
}

data class QqSourceCounts(
    val shared: Int,
    val protectedCount: Int,
    val removable: Int,
    val removableBytes: Long,
)

/** 按范围归档前的统计：还没归档的图片与缩略图，以及其中也出现在其他聊天里的 */
data class QqArchiveCounts(
    val images: Int,
    val imageBytes: Long,
    val thumbs: Int,
    val thumbBytes: Long,
    val shared: Int,
)

/** 全部已关联图片的汇总；[dirty] 为真时等待整体重建 */
data class QqSourceSummary(
    val imageCount: Int,
    val imageBytes: Long,
    val thumbCount: Int,
    val thumbBytes: Long,
    val dirty: Boolean,
)

data class QqFacetKindCount(val kind: Int, val chatType: Int, val count: Int)

/** 读取前各表的最大行号，之后写入的行都比它大 */
data class QqReadBaseline(val origins: Long, val families: Long, val paths: Long) {
    companion object {
        val START = QqReadBaseline(0, 0, 0)
    }
}

/** 消息的标识与编号 */
data class QqOriginId(@ColumnInfo(name = "message_key") val messageKey: Long, val id: Long)
data class QqPreviewFamilyMove(val id: Long, val fromGroup: Long?, val toGroup: Long)

/** 待核对的预览，配上同一时刻自己发出的原图（见 QqSentPreviewLinker） */
data class QqPreviewCandidate(
    val previewId: Long,
    val previewPath: String,
    val previewSize: Long = 0,
    val previewWidth: Int,
    val previewHeight: Int,
    val previewTime: Long,
    val rawPath: String,
    val rawWidth: Int,
    val rawHeight: Int,
    val rawTime: Long,
)
/** 同一张图（[pictureId]）涉及的一个家族（[family]）或一条路径（[path]），两者有且只有一个 */
data class QqPictureEdge(val pictureId: Long, val family: Long?, val path: String?)
/** 家族出现过的会话与发送人组合中最小和最大的一个 */
data class QqFamilyContextRange(val family: Long, val low: Long, val high: Long)
data class QqPathContextRange(val path: String, val low: Long, val high: Long)
data class QqOriginDetails(
    val conversationName: String, val senderName: String, val memberName: String,
    val chatType: Int, val messageTime: Long, val messageCount: Int, val accountName: String,
    /** 有消息以「原图」发送 */
    val sentOriginal: Boolean = false,
)

/** 浏览内容：图片，或 QQ 缩略图 */
enum class QqContent { IMAGES, THUMBNAILS }

/** 浏览范围（分类 id），都为空表示全部 */
data class QqScopeIds(val conversationId: Long? = null, val senderId: Long? = null)

/**
 * 能把别的家族或路径带进同一张图的消息：自己另记了家族或路径的，以及把所查的另记下来的。
 * 热门表情的消息大多不在其列，不必逐条取出
 */
private const val TOUCHED_ORIGINS = """SELECT o.id FROM qq_origins o WHERE o.family IN (:families)
        AND (EXISTS (SELECT 1 FROM qq_origin_families f WHERE f.origin_id = o.id)
            OR EXISTS (SELECT 1 FROM qq_origin_paths p WHERE p.origin_id = o.id))
    UNION SELECT origin_id FROM qq_origin_families WHERE family IN (:families)
    UNION SELECT origin_id FROM qq_origin_paths WHERE path IN (:paths)"""

/** 同一张图的标识：家族键，没有时各算各的 */
private const val PICTURE_OF_ORIGIN = "COALESCE(o.family, -o.id)"

/** 会话与发送人的组合 */
private const val PAIR = "((o.conversation_id << 32) + o.sender_id)"

private const val FACET_COLUMNS = """f.id AS id, f.`key` AS `key`, f.name AS name, '' AS alias,
    f.image_count AS count, f.image_bytes AS bytes, f.thumb_count AS thumbCount, f.thumb_bytes AS thumbBytes,
    f.chat_type AS chatType, f.latest_time AS latestTime,
    CASE WHEN f.chat_type = 3 THEN '全部账号' ELSE COALESCE(a.display_name, '') END AS accountName"""

// CROSS JOIN 固定连接顺序：先读关联表，再按主键查图片
private const val CONTEXT_SUMS = """
    SUM(+i.status = 'active' AND +i.source_type <> 'chatthumb') AS count,
    SUM(CASE WHEN +i.status = 'active' AND +i.source_type <> 'chatthumb' THEN i.size ELSE 0 END) AS bytes,
    SUM(+i.source_type = 'chatthumb' AND +i.status = 'thumbnail_trash') AS thumbCount,
    SUM(CASE WHEN +i.source_type = 'chatthumb' AND +i.status = 'thumbnail_trash' THEN i.size ELSE 0 END) AS thumbBytes"""

@Dao
interface QqSourceDao {
    /** 删除规划：与这些家族、路径同属一张图的全部家族与路径；只涉及所查家族本身的不返回 */
    @Query("""WITH touched(origin_id) AS ($TOUCHED_ORIGINS)
        SELECT DISTINCT $PICTURE_OF_ORIGIN AS pictureId, o.family AS family, NULL AS path
        FROM touched t CROSS JOIN qq_origins o ON o.id = t.origin_id WHERE o.family IS NOT NULL
        UNION SELECT DISTINCT $PICTURE_OF_ORIGIN, f.family, NULL
        FROM touched t CROSS JOIN qq_origin_families f ON f.origin_id = t.origin_id CROSS JOIN qq_origins o ON o.id = t.origin_id
        UNION SELECT DISTINCT $PICTURE_OF_ORIGIN, NULL, p.path
        FROM touched t CROSS JOIN qq_origin_paths p ON p.origin_id = t.origin_id CROSS JOIN qq_origins o ON o.id = t.origin_id""")
    suspend fun pictureEdges(families: List<Long>, paths: List<String>): List<QqPictureEdge>

    /** 每个家族出现过的会话与发送人组合中最小和最大的一个，两者不同即为共用 */
    @Query("""SELECT family, MIN(pair) AS low, MAX(pair) AS high FROM (
            SELECT o.family AS family, $PAIR AS pair FROM qq_origins o WHERE o.family IN (:families)
            UNION ALL SELECT f.family, $PAIR FROM qq_origin_families f CROSS JOIN qq_origins o ON o.id = f.origin_id WHERE f.family IN (:families))
        GROUP BY family""")
    suspend fun familyContextRange(families: List<Long>): List<QqFamilyContextRange>

    /** 同上，按消息另记的路径 */
    @Query("""SELECT p.path AS path, MIN($PAIR) AS low, MAX($PAIR) AS high
        FROM qq_origin_paths p CROSS JOIN qq_origins o ON o.id = p.origin_id WHERE p.path IN (:paths) GROUP BY p.path""")
    suspend fun pathContextRange(paths: List<String>): List<QqPathContextRange>

    /** [families] 中也出现在范围之外的；[conversationId]、[senderId] 为 null 时不限 */
    @Query("""SELECT DISTINCT family FROM (
            SELECT family, conversation_id, sender_id FROM qq_origins WHERE family IN (:families)
            UNION ALL SELECT f.family, o.conversation_id, o.sender_id FROM qq_origin_families f
                CROSS JOIN qq_origins o ON o.id = f.origin_id WHERE f.family IN (:families))
        WHERE (:conversationId IS NOT NULL AND conversation_id <> :conversationId) OR (:senderId IS NOT NULL AND sender_id <> :senderId)""")
    suspend fun familiesOutsideScope(families: List<Long>, conversationId: Long?, senderId: Long?): List<Long>

    /** 同上，按消息另记的路径 */
    @Query("""SELECT DISTINCT p.path FROM qq_origin_paths p CROSS JOIN qq_origins o ON o.id = p.origin_id WHERE p.path IN (:paths)
          AND ((:conversationId IS NOT NULL AND o.conversation_id <> :conversationId) OR (:senderId IS NOT NULL AND o.sender_id <> :senderId))""")
    suspend fun pathsOutsideScope(paths: List<String>, conversationId: Long?, senderId: Long?): List<String>

    /** [ids] 中出现在不止一个会话与发送人组合里的 */
    @Query("SELECT image_id FROM qq_image_contexts WHERE image_id IN (:ids) GROUP BY image_id HAVING COUNT(*) > 1")
    suspend fun idsInSeveralContexts(ids: List<Long>): List<Long>

    /** [ids] 中也出现在范围之外的；[conversationId]、[senderId] 为 null 时不限 */
    @Query("""SELECT DISTINCT image_id FROM qq_image_contexts WHERE image_id IN (:ids)
          AND ((:conversationId IS NOT NULL AND conversation_id <> :conversationId) OR (:senderId IS NOT NULL AND sender_id <> :senderId))""")
    suspend fun idsOutsideScope(ids: List<Long>, conversationId: Long?, senderId: Long?): List<Long>

    // ---- 统计缓存（见 QqSourceStatsSql） ----

    @Query("SELECT dirty FROM qq_source_cache WHERE id = 1")
    fun observeCacheDirty(): Flow<Boolean?>

    @Query("UPDATE qq_source_cache SET dirty = 1 WHERE id = 1")
    suspend fun markDirty()

    @Query("SELECT COALESCE((SELECT dirty FROM qq_source_cache WHERE id = 1), 1)")
    suspend fun cacheDirty(): Boolean

    @Query("""SELECT image_count AS imageCount, image_bytes AS imageBytes, thumb_count AS thumbCount,
        thumb_bytes AS thumbBytes, dirty FROM qq_source_cache WHERE id = 1""")
    fun observeSummary(): Flow<QqSourceSummary?>

    /** 分类列表，没有图的不列出，发送人也按群名片搜索。[chatType] 小于 0 时不限；[order]：0 占用空间、1 数量、2 最近、3 名称 */
    @Query("""SELECT $FACET_COLUMNS
        FROM qq_source_facets f LEFT JOIN qq_source_accounts a ON a.account_key = f.account_key
        WHERE f.kind = :kind AND (:chatType < 0 OR f.chat_type = :chatType OR (:chatType = 2 AND f.chat_type = 3))
          AND f.image_count + f.thumb_count > 0
          AND (:search = '' OR instr(lower(f.name), lower(:search)) > 0
              OR f.id IN (SELECT sender_id FROM qq_source_members WHERE instr(lower(card), lower(:search)) > 0))
        ORDER BY CASE WHEN f.chat_type = 3 THEN 0 ELSE 1 END,
            CASE WHEN :order = 3 THEN f.name END ASC,
            CASE :order WHEN 0 THEN f.image_bytes + f.thumb_bytes WHEN 1 THEN f.image_count + f.thumb_count ELSE f.latest_time END DESC,
            f.name""")
    fun observeFacets(kind: Int, chatType: Int, search: String, order: Int): Flow<List<QqSourceFacet>>

    @Query("""SELECT kind, chat_type AS chatType, COUNT(*) AS count FROM qq_source_facets
        WHERE image_count + thumb_count > 0 GROUP BY kind, chat_type""")
    fun observeFacetKindCounts(): Flow<List<QqFacetKindCount>>

    /** 浏览页的标题与总量 */
    @Query("""SELECT $FACET_COLUMNS
        FROM qq_source_facets f LEFT JOIN qq_source_accounts a ON a.account_key = f.account_key
        WHERE f.kind = :kind AND f.`key` = :key""")
    fun observeFacet(kind: Int, key: String): Flow<QqSourceFacet?>

    @Query("SELECT id FROM qq_source_facets WHERE kind = :kind AND `key` = :key")
    suspend fun facetId(kind: Int, key: String): Long?

    // ---- 浏览页的二级筛选 ----
    // 沿索引顺序分组，不排序：大群的几百万行放不进内存

    /** 会话里的成员，优先显示群名片 */
    @Query("""SELECT * FROM (
        SELECT f.id AS id, f.`key` AS `key`,
            CASE WHEN COALESCE(m.card, '') <> '' THEN m.card ELSE f.name END AS name,
            CASE WHEN COALESCE(m.card, '') <> '' AND f.name <> '' AND m.card <> f.name THEN f.name ELSE '' END AS alias,
            $CONTEXT_SUMS,
            0 AS chatType, COALESCE(m.latest_time, f.latest_time) AS latestTime, '' AS accountName
        FROM qq_image_contexts c
        CROSS JOIN images i ON i.id = c.image_id
        CROSS JOIN qq_source_facets f ON f.id = c.sender_id
        LEFT JOIN qq_source_members m ON m.conversation_id = c.conversation_id AND m.sender_id = c.sender_id
        WHERE c.conversation_id = :conversationId
        GROUP BY c.sender_id
    ) WHERE count + thumbCount > 0 ORDER BY bytes + thumbBytes DESC, count + thumbCount DESC""")
    fun observeConversationMembers(conversationId: Long): Flow<List<QqSourceFacet>>

    /** 发送人出现过的会话 */
    @Query("""SELECT * FROM (
        SELECT f.id AS id, f.`key` AS `key`, f.name AS name, '' AS alias,
            $CONTEXT_SUMS,
            f.chat_type AS chatType, f.latest_time AS latestTime,
            CASE WHEN f.chat_type = 3 THEN '全部账号' ELSE COALESCE(a.display_name, '') END AS accountName
        FROM qq_image_contexts c
        CROSS JOIN images i ON i.id = c.image_id
        CROSS JOIN qq_source_facets f ON f.id = c.conversation_id
        LEFT JOIN qq_source_accounts a ON a.account_key = f.account_key
        WHERE c.sender_id = :senderId
        GROUP BY c.conversation_id
    ) WHERE count + thumbCount > 0 ORDER BY bytes + thumbBytes DESC, count + thumbCount DESC""")
    fun observeSenderConversations(senderId: Long): Flow<List<QqSourceFacet>>

    // ---- 范围内的图片（SQL 见 QqScopeSql） ----

    @RawQuery
    suspend fun queryCounts(query: SupportSQLiteQuery): QqSourceCounts

    @RawQuery
    suspend fun queryBytes(query: SupportSQLiteQuery): Long

    @RawQuery
    suspend fun queryArchiveCounts(query: SupportSQLiteQuery): QqArchiveCounts

    @Query("SELECT COALESCE(MAX(id), 0) FROM images")
    suspend fun maxImageId(): Long

    // ---- 导入 ----

    @Upsert
    suspend fun putAccount(account: QqSourceAccountEntity)

    /** 读取位置引用账号，所以先建上；名称读完再写 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addAccount(account: QqSourceAccountEntity)

    @Insert
    suspend fun addFacet(facet: QqSourceFacetEntity): Long

    @Query("SELECT * FROM qq_source_facets WHERE kind = :kind AND `key` = :key")
    suspend fun facet(kind: Int, key: String): QqSourceFacetEntity?

    @Query("UPDATE qq_source_facets SET name = :name, latest_time = :latest WHERE id = :id")
    suspend fun updateFacet(id: Long, name: String, latest: Long)

    @Query("SELECT * FROM qq_source_members WHERE conversation_id = :conversationId")
    suspend fun members(conversationId: Long): List<QqSourceMemberEntity>

    @Upsert
    suspend fun putMembers(members: List<QqSourceMemberEntity>)

    /** 不返回编号：Room 为此每行要多查两次 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertOrigins(origins: List<QqOriginEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPaths(paths: List<QqOriginPathEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertFamilies(families: List<QqOriginFamilyEntity>)

    @Query("SELECT message_key, id FROM qq_origins WHERE message_key IN (:keys)")
    suspend fun originIds(keys: List<Long>): List<QqOriginId>

    /** 更新读取时间，返回其中以前读过的条数。只改这一列：图片类型在索引里，一起写会把整个索引重写一遍 */
    @Query("UPDATE qq_origins SET seen_at = :seenAt WHERE message_key IN (:keys)")
    suspend fun markSeen(keys: List<Long>, seenAt: Long): Int

    /** 补上与这次读到的不一样的图片属性 */
    @Query("""UPDATE qq_origins SET pic_type = :picType, pic_sub_type = :picSubType, sent_original = :original
        WHERE message_key IN (:keys) AND (pic_type <> :picType OR pic_sub_type <> :picSubType OR sent_original <> :original)""")
    suspend fun updatePictureInfo(keys: List<Long>, picType: Int, picSubType: Int, original: Boolean)

    /** [accounts] 各消息表中最早的一次完整读取时间，没有时为 null */
    @Query("SELECT MIN(full_read_at) FROM qq_read_marks WHERE account_key IN (:accounts)")
    suspend fun oldestFullRead(accounts: List<String>): Long?

    /** 最近一次完整读取的时间；之后没再见到的消息已在 QQ 里删除 */
    @Query("UPDATE qq_source_cache SET complete_read_at = :at WHERE id = 1 AND complete_read_at <> :at")
    suspend fun setCompleteReadAt(at: Long)

    @Query("SELECT COALESCE((SELECT complete_read_at FROM qq_source_cache WHERE id = 1), 0)")
    fun observeCompleteReadAt(): Flow<Long>

    @Query("""SELECT COALESCE((SELECT MAX(id) FROM qq_origins), 0) AS origins,
        COALESCE((SELECT MAX(rowid) FROM qq_origin_families), 0) AS families,
        COALESCE((SELECT MAX(rowid) FROM qq_origin_paths), 0) AS paths""")
    suspend fun readBaseline(): QqReadBaseline

    /**
     * 待核对的预览：还没关联任何消息的 chatimg，修改时间比 [senders] 自己发的原图早 [after] 毫秒到晚 [before] 毫秒。
     * 从自己发的消息查起，数量少；反过来查，一张热门表情就要翻几千条消息
     */
    @Query("""WITH sent(family) AS (
            SELECT o.family FROM qq_origins o INDEXED BY index_qq_origins_sender_id WHERE o.sender_id IN (:senders)
            UNION SELECT f.family FROM qq_origins o INDEXED BY index_qq_origins_sender_id
                CROSS JOIN qq_origin_families f ON f.origin_id = o.id WHERE o.sender_id IN (:senders))
        SELECT c.id AS previewId, c.path AS previewPath, c.size AS previewSize, c.width AS previewWidth,
        c.height AS previewHeight, c.mtime AS previewTime, r.path AS rawPath, r.width AS rawWidth, r.height AS rawHeight, r.mtime AS rawTime
        FROM sent CROSS JOIN images r ON r.variant_group = sent.family
        CROSS JOIN images c INDEXED BY index_images_stats
            ON c.status IN ('active', 'archived') AND c.source_type = 'chatimg' AND c.mtime BETWEEN r.mtime - :after AND r.mtime + :before
        WHERE r.source_type = 'chatraw' AND r.status IN ('active', 'archived')
          AND NOT EXISTS (SELECT 1 FROM qq_image_contexts x WHERE x.image_id = c.id)
          AND NOT EXISTS (SELECT 1 FROM qq_preview_checks k WHERE k.path = c.path AND k.size = c.size)""")
    suspend fun sentPreviewCandidates(senders: List<Long>, before: Long, after: Long): List<QqPreviewCandidate>

    @Upsert
    suspend fun putPreviewChecks(checks: List<QqPreviewCheckEntity>)

    /** 还没并进原图那一家的预览，以及两边的家族键 */
    @Query("""SELECT i.id AS id, i.variant_group AS fromGroup, r.variant_group AS toGroup
        FROM qq_preview_checks k CROSS JOIN images i ON i.path = k.path CROSS JOIN images r ON r.path = k.raw_path
        WHERE k.raw_path IS NOT NULL AND i.size = k.size AND r.variant_group IS NOT NULL
          AND i.variant_group IS NOT r.variant_group""")
    suspend fun previewFamilyMoves(): List<QqPreviewFamilyMove>

    @Query("SELECT * FROM qq_source_accounts ORDER BY display_name, account_key")
    fun observeAccounts(): Flow<List<QqSourceAccountEntity>>

    /** 一张图的全部消息，按会话与发送人归并 */
    @Query("""SELECT c.name AS conversationName, s.name AS senderName, COALESCE(m.card, '') AS memberName, o.chat_type AS chatType,
        MAX(o.message_time) AS messageTime, COUNT(*) AS messageCount, COALESCE(a.display_name, '') AS accountName,
        MAX(o.sent_original) AS sentOriginal
        FROM (SELECT f.id AS id FROM images i CROSS JOIN qq_origins f ON f.family = i.variant_group WHERE i.id = :imageId
            UNION SELECT f.origin_id FROM images i CROSS JOIN qq_origin_families f ON f.family = i.variant_group WHERE i.id = :imageId
            UNION SELECT p.origin_id FROM images i LEFT JOIN quarantine q ON q.image_id = i.id
                CROSS JOIN qq_origin_paths p ON p.path = COALESCE(q.original_path, i.path) WHERE i.id = :imageId) l
        CROSS JOIN qq_origins o ON o.id = l.id
        CROSS JOIN qq_source_facets c ON c.id = o.conversation_id
        CROSS JOIN qq_source_facets s ON s.id = o.sender_id
        LEFT JOIN qq_source_members m ON m.conversation_id = o.conversation_id AND m.sender_id = o.sender_id
        LEFT JOIN qq_source_accounts a ON a.account_key = s.account_key
        GROUP BY o.conversation_id, o.sender_id ORDER BY messageTime DESC""")
    fun observeImageOrigins(imageId: Long): Flow<List<QqOriginDetails>>

    // ---- 读取位置（增量读取） ----

    @Query("SELECT * FROM qq_read_marks WHERE account_key = :accountKey")
    suspend fun readMarks(accountKey: String): List<QqReadMarkEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putReadMarks(marks: List<QqReadMarkEntity>)

    /** 没读完整的表，下次从头读 */
    @Query("DELETE FROM qq_read_marks WHERE account_key = :accountKey AND table_name IN (:tables)")
    suspend fun deleteReadMarks(accountKey: String, tables: Collection<String>)

    /** 读取过的账号数；后台自动读取只在读过一次之后进行 */
    @Query("SELECT COUNT(DISTINCT account_key) FROM qq_read_marks")
    suspend fun markedAccounts(): Int

    // ---- 自动归档名单（键为 '' 表示不限） ----

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun addAutoArchive(entry: QqAutoArchiveEntity)

    @Query("DELETE FROM qq_auto_archive WHERE conversation_key = :conversationKey AND sender_key = :senderKey")
    suspend fun removeAutoArchive(conversationKey: String, senderKey: String)

    @Query("SELECT * FROM qq_auto_archive ORDER BY created_at DESC")
    fun observeAutoArchive(): Flow<List<QqAutoArchiveEntity>>

    @Query("SELECT * FROM qq_auto_archive")
    suspend fun autoArchiveEntries(): List<QqAutoArchiveEntity>
}

/** 浏览范围的 SQL。分类范围从关联表取图片 id 再查图片；「全部」走图片表的索引，再核对有没有关联 */
object QqScopeSql {
    /** 超过这么多张时，扫一遍统计索引比逐张查快 */
    private const val MANY_PICTURES = 1_000

    private fun content(content: QqContent, indexed: Boolean): String {
        val p = if (indexed) "" else "+"
        return when (content) {
            QqContent.IMAGES -> "(${p}i.status = 'active' AND ${p}i.source_type <> 'chatthumb')"
            QqContent.THUMBNAILS -> "(${p}i.status = 'thumbnail_trash' AND ${p}i.source_type = 'chatthumb')"
        }
    }

    private fun contents(set: Set<QqContent>, indexed: Boolean): String =
        set.joinToString(" OR ", prefix = "(", postfix = ")") { content(it, indexed) }

    private fun scope(ids: QqScopeIds): Pair<String, List<Any>> = when {
        ids.conversationId != null && ids.senderId != null ->
            "i.id IN (SELECT image_id FROM qq_image_contexts WHERE conversation_id = ? AND sender_id = ?)" to
                listOf(ids.conversationId, ids.senderId)
        ids.conversationId != null ->
            "i.id IN (SELECT image_id FROM qq_image_contexts WHERE conversation_id = ?)" to listOf(ids.conversationId)
        ids.senderId != null ->
            "i.id IN (SELECT image_id FROM qq_image_contexts WHERE sender_id = ?)" to listOf(ids.senderId)
        else -> "EXISTS (SELECT 1 FROM qq_image_contexts c WHERE c.image_id = i.id)" to emptyList()
    }

    private fun where(ids: QqScopeIds, set: Set<QqContent>): Pair<String, List<Any>> {
        val (scopeSql, args) = scope(ids)
        val all = ids.conversationId == null && ids.senderId == null
        return "${contents(set, indexed = all)} AND $scopeSql" to args
    }

    private fun query(sql: String, args: List<Any>) = SimpleSQLiteQuery(sql, args.toTypedArray())

    /** 浏览网格的清单。[stacked] 时同一张图只留代表图、按整组合计；[count] 是范围里的张数，图多时走统计索引 */
    fun index(ids: QqScopeIds, content: QqContent, sort: SourceSort, stacked: Boolean, count: Int = 0): SupportSQLiteQuery {
        val all = ids.conversationId == null && ids.senderId == null
        val many = all || count > MANY_PICTURES
        val (scopeSql, args) = scope(ids)
        val merged = stacked && content == QqContent.IMAGES
        // `+image_id` 先取成集合，不逐张查关联表
        val scoped = if (all) "i.id IN (SELECT +image_id FROM qq_image_contexts)" else scopeSql
        // 旧版 SQLite 自己选不到统计索引，直接指定
        val images = if (many) "images i INDEXED BY index_images_stats" else "images i"
        return gridQuery(
            "$images WHERE ${content(content, indexed = many)} AND $scoped" + if (merged) " AND +i.variant_hidden = 0" else "", args, sort,
            id = "i.id", time = "i.mtime", bytes = if (merged) "i.variant_bytes" else "i.size",
        )
    }

    /** 也出现在范围之外的图片 */
    private fun shared(ids: QqScopeIds): Pair<String, List<Any>> {
        val terms = ArrayList<String>()
        val args = ArrayList<Any>()
        ids.conversationId?.let { terms += "o.conversation_id <> ?"; args += it }
        ids.senderId?.let { terms += "o.sender_id <> ?"; args += it }
        if (terms.isEmpty()) return "0" to emptyList()
        return "EXISTS (SELECT 1 FROM qq_image_contexts o WHERE o.image_id = i.id AND (${terms.joinToString(" OR ")}))" to args
    }

    private const val PROTECTED = "i.is_protected = 1"

    /** [before] 为 null 时不限 */
    private fun olderThan(where: Pair<String, List<Any>>, before: Long?): Pair<String, List<Any>> =
        if (before == null) where else "${where.first} AND +i.mtime < ?" to where.second + before

    /** 按范围清理前的统计，共用的与归档的分别计数 */
    fun counts(ids: QqScopeIds, set: Set<QqContent>, includeShared: Boolean, before: Long? = null): SupportSQLiteQuery {
        val (w, whereArgs) = olderThan(where(ids, set), before)
        val (sharedSql, sharedArgs) = shared(ids)
        val removable = "(NOT $PROTECTED AND (${if (includeShared) 1 else 0} OR NOT $sharedSql))"
        val sql = """SELECT COALESCE(SUM(CASE WHEN $sharedSql THEN 1 ELSE 0 END), 0) AS shared,
            COALESCE(SUM(CASE WHEN $PROTECTED THEN 1 ELSE 0 END), 0) AS protectedCount,
            COALESCE(SUM(CASE WHEN $removable THEN 1 ELSE 0 END), 0) AS removable,
            COALESCE(SUM(CASE WHEN $removable THEN i.size ELSE 0 END), 0) AS removableBytes
            FROM images i WHERE $w"""
        // 参数按出现顺序排列
        return query(sql, sharedArgs + sharedArgs + sharedArgs + whereArgs)
    }

    /** 连同其他版本会移走的大小，每个文件只算一次 */
    fun linkedBytes(ids: QqScopeIds, set: Set<QqContent>, includeShared: Boolean, before: Long? = null): SupportSQLiteQuery {
        val (w, whereArgs) = olderThan(where(ids, set), before)
        val (sharedSql, sharedArgs) = shared(ids)
        val sharedFilter = if (includeShared) "" else " AND NOT $sharedSql"
        return query(
            """WITH picked AS (SELECT i.id, i.variant_group FROM images i WHERE $w AND NOT $PROTECTED$sharedFilter)
                SELECT COALESCE(SUM(f.size), 0) FROM images f
                WHERE +f.status IN ('active', 'thumbnail_trash') AND +f.is_protected = 0
                  AND (f.id IN (SELECT id FROM picked) OR f.variant_group IN (SELECT variant_group FROM picked))""",
            if (includeShared) whereArgs else whereArgs + sharedArgs,
        )
    }

    /** 按范围归档前的统计（见 [QqArchiveCounts]） */
    fun archiveCounts(ids: QqScopeIds): SupportSQLiteQuery {
        val (w, whereArgs) = where(ids, setOf(QqContent.IMAGES, QqContent.THUMBNAILS))
        val (sharedSql, sharedArgs) = shared(ids)
        val sql = """SELECT
            COALESCE(SUM(CASE WHEN i.source_type <> 'chatthumb' THEN 1 ELSE 0 END), 0) AS images,
            COALESCE(SUM(CASE WHEN i.source_type <> 'chatthumb' THEN i.size ELSE 0 END), 0) AS imageBytes,
            COALESCE(SUM(CASE WHEN i.source_type = 'chatthumb' THEN 1 ELSE 0 END), 0) AS thumbs,
            COALESCE(SUM(CASE WHEN i.source_type = 'chatthumb' THEN i.size ELSE 0 END), 0) AS thumbBytes,
            COALESCE(SUM(CASE WHEN $sharedSql THEN 1 ELSE 0 END), 0) AS shared
            FROM images i WHERE $w AND +i.is_protected = 0"""
        return query(sql, sharedArgs + whereArgs)
    }

    /** 按范围归档的图片 */
    fun archiveIds(ids: QqScopeIds): SupportSQLiteQuery {
        val (scopeSql, args) = scope(ids)
        return query("SELECT i.id FROM images i WHERE +i.status IN ('active', 'thumbnail_trash', 'missing') AND +i.is_protected = 0 AND $scopeSql ORDER BY i.id", args)
    }

    /** 可清理的图片 */
    fun removableIds(ids: QqScopeIds, set: Set<QqContent>, includeShared: Boolean, before: Long? = null): SupportSQLiteQuery {
        val (w, whereArgs) = olderThan(where(ids, set), before)
        val (sharedSql, sharedArgs) = shared(ids)
        return query(
            "SELECT i.id FROM images i WHERE $w AND NOT $PROTECTED${if (includeShared) "" else " AND NOT $sharedSql"} ORDER BY i.id",
            if (includeShared) whereArgs else whereArgs + sharedArgs,
        )
    }
}
