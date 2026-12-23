package com.xjw.qalbum.data.db

import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * 来源统计的 SQL，图片与 QQ 缩略图分开统计。
 *
 * - 没标脏时，图片变化与新增的关联由触发器增量更新，读取聊天来源后由 [applyNew] 补上新增的；
 * - 标脏后触发器停止维护，由 QqSourceStatsBuilder 分段重建。
 */
object QqSourceStatsSql {

    private fun img(row: String) = "($row.status = 'active' AND $row.source_type <> 'chatthumb')"
    private fun thumb(row: String) = "($row.source_type = 'chatthumb' AND $row.status = 'thumbnail_trash')"
    private fun counted(row: String) = "(${img(row)} OR ${thumb(row)})"

    /** 计数列的变化量：减去 [minus] 行的，加上 [plus] 行的 */
    private fun deltas(minus: String?, plus: String?): String {
        fun term(sign: String, row: String?, kind: (String) -> String, bytes: Boolean) =
            row?.let { " $sign ${kind(it)}" + if (bytes) " * $it.size" else "" }.orEmpty()
        fun column(name: String, kind: (String) -> String, bytes: Boolean) =
            "$name = $name" + term("-", minus, kind, bytes) + term("+", plus, kind, bytes)
        return listOf(
            column("image_count", ::img, false),
            column("image_bytes", ::img, true),
            column("thumb_count", ::thumb, false),
            column("thumb_bytes", ::thumb, true),
        ).joinToString(", ")
    }

    private const val CLEAN = "(SELECT dirty FROM qq_source_cache WHERE id = 1) = 0"
    private fun facetsOf(imageId: String) = """id IN (
        SELECT conversation_id FROM qq_image_contexts WHERE image_id = $imageId
        UNION SELECT sender_id FROM qq_image_contexts WHERE image_id = $imageId)"""

    const val ENSURE_CACHE_ROW =
        "INSERT OR IGNORE INTO qq_source_cache(id, dirty, image_count, image_bytes, thumb_count, thumb_bytes) VALUES(1, 1, 0, 0, 0, 0)"

    const val MARK_DIRTY = "UPDATE qq_source_cache SET dirty = 1 WHERE id = 1"

    /** 关联删除、名称变化时标脏，其余由触发器增量更新。分类还没建的（新群、新发送人）跳过，由 [applyNew] 补上 */
    fun createTriggers(db: SupportSQLiteDatabase) {
        createNameAndStateTriggers(db)
        fun added(kind: (String) -> String, bytes: Boolean) =
            "COALESCE((SELECT " + (if (bytes) "CASE WHEN ${kind("i")} THEN i.size ELSE 0 END" else kind("i")) +
                " FROM images i WHERE i.id = NEW.image_id), 0)"
        val additions = listOf(
            "image_count = image_count + " + added(::img, false),
            "image_bytes = image_bytes + " + added(::img, true),
            "thumb_count = thumb_count + " + added(::thumb, false),
            "thumb_bytes = thumb_bytes + " + added(::thumb, true),
        ).joinToString(", ")
        // 两个分类都在才写入；只计入这张图还没算过的分类
        val pair = """FROM qq_origins o
            CROSS JOIN qq_source_facets cf ON cf.kind = 0 AND cf.`key` = o.conversation_key
            CROSS JOIN qq_source_facets sf ON sf.kind = 1 AND sf.`key` = o.sender_key
            WHERE o.id = NEW.origin_id"""
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS qq_stats_link_insert
            AFTER INSERT ON image_qq_origins
            WHEN $CLEAN
            BEGIN
              UPDATE qq_source_facets SET $additions WHERE id IN (
                SELECT cf.id $pair AND NOT EXISTS (SELECT 1 FROM qq_image_contexts c WHERE c.image_id = NEW.image_id AND c.conversation_id = cf.id)
                UNION
                SELECT sf.id $pair AND NOT EXISTS (SELECT 1 FROM qq_image_contexts c WHERE c.image_id = NEW.image_id AND c.sender_id = sf.id));
              UPDATE qq_source_cache SET $additions
                WHERE id = 1 AND NOT EXISTS (SELECT 1 FROM qq_image_contexts WHERE image_id = NEW.image_id) AND EXISTS (SELECT 1 $pair);
              INSERT OR IGNORE INTO qq_image_contexts(image_id, conversation_id, sender_id) SELECT NEW.image_id, cf.id, sf.id $pair;
            END""")
    }

    private fun createNameAndStateTriggers(db: SupportSQLiteDatabase) {
        val dirty = "UPDATE qq_source_cache SET dirty = 1 WHERE id = 1 AND dirty = 0;"
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS dirty_qq_links_delete
            AFTER DELETE ON image_qq_origins BEGIN $dirty END""")
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS dirty_qq_origin_names
            AFTER UPDATE OF conversation_name,sender_name,member_name ON qq_origins
            WHEN OLD.conversation_name <> NEW.conversation_name OR OLD.sender_name <> NEW.sender_name OR OLD.member_name <> NEW.member_name
            BEGIN $dirty END""")
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS dirty_qq_account_names
            AFTER UPDATE OF display_name ON qq_source_accounts WHEN OLD.display_name <> NEW.display_name
            BEGIN $dirty END""")
        // 从所在的每个会话与发送人里减去旧的、加上新的
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS qq_stats_image_update
            AFTER UPDATE OF status, size, source_type ON images
            WHEN (OLD.status IS NOT NEW.status OR OLD.size IS NOT NEW.size OR OLD.source_type IS NOT NEW.source_type)
              AND (${counted("OLD")} OR ${counted("NEW")})
              AND $CLEAN
              AND EXISTS (SELECT 1 FROM qq_image_contexts WHERE image_id = NEW.id)
            BEGIN
              UPDATE qq_source_facets SET ${deltas("OLD", "NEW")} WHERE ${facetsOf("NEW.id")};
              UPDATE qq_source_cache SET ${deltas("OLD", "NEW")} WHERE id = 1;
            END""")
        // 图片行被删除：减去贡献并清掉关联
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS qq_stats_image_delete
            AFTER DELETE ON images
            WHEN EXISTS (SELECT 1 FROM qq_image_contexts WHERE image_id = OLD.id)
            BEGIN
              UPDATE qq_source_facets SET ${deltas("OLD", null)} WHERE $CLEAN AND ${counted("OLD")} AND ${facetsOf("OLD.id")};
              UPDATE qq_source_cache SET ${deltas("OLD", null)} WHERE id = 1 AND dirty = 0 AND ${counted("OLD")};
              DELETE FROM qq_image_contexts WHERE image_id = OLD.id;
            END""")
    }

    // ---- 整体重建与读取后的增量更新 ----
    // Android 的 SQLite 把临时表与排序都放在内存里，几百万条来源整表分组要用上 GB。
    // 所以每一步只处理一小段：沿索引顺序分组，或按行号、按分类分段

    /** 会话分类的各列。都取最大值，分段并入与一次算完的结果相同 */
    private const val CONVERSATION_VALUES =
        "MAX(conversation_name), MAX(conversation_name), MAX(account_key), MAX(chat_type), MAX(message_time)"

    /** 发送人分类的各列；搜索文本之后由 [updateSenderSearchText] 加上群名片 */
    private const val SENDER_VALUES = "MAX(sender_name), MAX(sender_name), MAX(account_key), 0, MAX(message_time)"

    /** 两种分类，及其在来源表里的列与索引 */
    enum class FacetKind(val kind: Int, val column: String, val index: String, val values: String) {
        CONVERSATION(0, "conversation_key", "index_qq_origins_conversation_key", CONVERSATION_VALUES),
        SENDER(1, "sender_key", "index_qq_origins_sender_key", SENDER_VALUES),
    }

    private const val INSERT_FACETS = """INSERT OR IGNORE INTO qq_source_facets(kind, `key`, name, search_text, account_key, chat_type,
        latest_time, image_count, image_bytes, thumb_count, thumb_bytes)"""

    /** [after] 之后第 [rows] 条来源的键，剩下不足时为 null。按条数分段：按键数分时，一个大群就有上百万条 */
    fun facetKeyBoundary(db: SupportSQLiteDatabase, kind: FacetKind, after: String, rows: Int): String? =
        db.query("""SELECT ${kind.column} FROM qq_origins INDEXED BY ${kind.index} WHERE ${kind.column} > ?
            ORDER BY ${kind.column} LIMIT 1 OFFSET ${rows - 1}""", arrayOf(after)).use { c -> if (c.moveToFirst()) c.getString(0) else null }

    /** 第 1 步：建上键在 (after, upTo] 范围内还没有的分类，[upTo] 为 null 时到末尾 */
    fun insertFacets(db: SupportSQLiteDatabase, kind: FacetKind, after: String, upTo: String?) {
        val range = if (upTo == null) "${kind.column} > ?" else "${kind.column} > ? AND ${kind.column} <= ?"
        db.execSQL("""$INSERT_FACETS SELECT ${kind.kind}, ${kind.column}, ${kind.values}, 0, 0, 0, 0
            FROM qq_origins INDEXED BY ${kind.index} WHERE $range GROUP BY ${kind.column}""", listOfNotNull(after, upTo).toTypedArray())
    }

    /** 第 1 步：重算已有分类的名称等 */
    fun refreshFacets(db: SupportSQLiteDatabase, kind: FacetKind, afterId: Long, upToId: Long) =
        db.execSQL(refresh(kind, "+kind = ${kind.kind} AND id > ? AND id <= ?"), arrayOf<Any>(afterId, upToId))

    /** 按全部来源重算选出的分类 */
    private fun refresh(kind: FacetKind, where: String) = """UPDATE qq_source_facets
        SET (name, search_text, account_key, chat_type, latest_time) =
            (SELECT ${kind.values} FROM qq_origins WHERE ${kind.column} = qq_source_facets.`key`)
        WHERE $where AND EXISTS (SELECT 1 FROM qq_origins WHERE ${kind.column} = qq_source_facets.`key`)"""

    /** 第 2 步：把一段来源的群名片与最近时间并进 qq_source_members */
    fun mergeMembers(db: SupportSQLiteDatabase, afterRowid: Long, upToRowid: Long) {
        db.execSQL("DROP TABLE IF EXISTS temp.qq_member_part")
        db.execSQL("""CREATE TEMP TABLE qq_member_part(cid INTEGER NOT NULL, sid INTEGER NOT NULL, card TEXT NOT NULL,
            latest INTEGER NOT NULL, PRIMARY KEY(cid, sid))""")
        db.execSQL("""INSERT INTO temp.qq_member_part SELECT cf.id, sf.id, MAX(o.member_name), MAX(o.message_time) FROM qq_origins o
            CROSS JOIN qq_source_facets cf ON cf.kind = 0 AND cf.`key` = o.conversation_key
            CROSS JOIN qq_source_facets sf ON sf.kind = 1 AND sf.`key` = o.sender_key
            WHERE o.rowid > ? AND o.rowid <= ? GROUP BY o.conversation_key, o.sender_key""", arrayOf<Any>(afterRowid, upToRowid))
        db.execSQL("""UPDATE qq_source_members SET (card, latest_time) = (SELECT max(qq_source_members.card, p.card),
                max(qq_source_members.latest_time, p.latest) FROM temp.qq_member_part p WHERE p.cid = conversation_id AND p.sid = sender_id)
            WHERE (conversation_id, sender_id) IN (SELECT cid, sid FROM temp.qq_member_part)""")
        db.execSQL("""INSERT OR IGNORE INTO qq_source_members(conversation_id, sender_id, card, latest_time)
            SELECT cid, sid, card, latest FROM temp.qq_member_part""")
        db.execSQL("DROP TABLE temp.qq_member_part")
    }

    /** 发送人的搜索文本：名称加上在各群的群名片。[touchedOnly] 时只算 temp.qq_touched 里的 */
    fun updateSenderSearchText(db: SupportSQLiteDatabase, touchedOnly: Boolean) {
        val touched = "`key` IN (SELECT `key` FROM temp.qq_touched WHERE kind = 1)"
        val senders = if (touchedOnly) "sender_id IN (SELECT id FROM qq_source_facets WHERE kind = 1 AND $touched)" else "1"
        db.execSQL("DROP TABLE IF EXISTS temp.qq_sender_cards")
        db.execSQL("CREATE TEMP TABLE qq_sender_cards(sid INTEGER PRIMARY KEY NOT NULL, cards TEXT)")
        db.execSQL("""INSERT INTO temp.qq_sender_cards SELECT sender_id, GROUP_CONCAT(DISTINCT NULLIF(card, ''))
            FROM qq_source_members WHERE $senders GROUP BY sender_id""")
        db.execSQL("""UPDATE qq_source_facets SET search_text = COALESCE(NULLIF(name, ''), '') || ' ' ||
                COALESCE((SELECT cards FROM temp.qq_sender_cards WHERE sid = qq_source_facets.id), '')
            WHERE kind = 1${if (touchedOnly) " AND $touched" else ""}""")
        db.execSQL("DROP TABLE temp.qq_sender_cards")
    }

    /** 关联表涉及的图片 id 范围，用来算进度 */
    const val LINKED_IMAGE_RANGE = "SELECT COALESCE(MIN(image_id), 0), COALESCE(MAX(image_id), 0) FROM image_qq_origins"

    /** [afterId] 之后第 [rows] 条关联的图片 id，剩下不足时为 null。按条数分段，热门表情一张就有几千条 */
    fun linkedImageBoundary(db: SupportSQLiteDatabase, afterId: Long, rows: Int): Long? =
        db.query("SELECT image_id FROM image_qq_origins WHERE image_id > ? ORDER BY image_id LIMIT 1 OFFSET ${rows - 1}", arrayOf<Any>(afterId))
            .use { c -> if (c.moveToFirst()) c.getLong(0) else null }

    /** 第 3 步：把一段关联投影成图片、会话、发送人，已有的跳过 */
    const val CONTEXTS_IN_RANGE = """INSERT OR IGNORE INTO qq_image_contexts(image_id, conversation_id, sender_id)
        SELECT l.image_id, cf.id, sf.id FROM image_qq_origins l
        CROSS JOIN qq_origins o ON o.id = l.origin_id
        CROSS JOIN qq_source_facets cf ON cf.kind = 0 AND cf.`key` = o.conversation_key
        CROSS JOIN qq_source_facets sf ON sf.kind = 1 AND sf.`key` = o.sender_key
        WHERE l.image_id > ? AND l.image_id <= ?"""

    fun contextsInRange(db: SupportSQLiteDatabase, afterId: Long, upToId: Long) =
        db.execSQL(CONTEXTS_IN_RANGE, arrayOf<Any>(afterId, upToId))

    /** 张数与大小；用 + 号避开状态索引 */
    private const val COUNTS = """COALESCE(SUM(+i.status = 'active' AND +i.source_type <> 'chatthumb'), 0),
        COALESCE(SUM(CASE WHEN +i.status = 'active' AND +i.source_type <> 'chatthumb' THEN i.size ELSE 0 END), 0),
        COALESCE(SUM(+i.source_type = 'chatthumb' AND +i.status = 'thumbnail_trash'), 0),
        COALESCE(SUM(CASE WHEN +i.source_type = 'chatthumb' AND +i.status = 'thumbnail_trash' THEN i.size ELSE 0 END), 0)"""

    /** 一个分类的计数，内存里只放这一类的图片 id */
    private fun facetCounts(column: String) = """(SELECT $COUNTS FROM images i
        WHERE i.id IN (SELECT image_id FROM qq_image_contexts WHERE $column = qq_source_facets.id))"""

    /** 第 4 步：按当前状态重算计数并清除脏标记。必须在一个事务里，期间触发器还没恢复，分开做会漏掉变化 */
    val recount: List<String> = listOf(
        ENSURE_CACHE_ROW,
        "UPDATE qq_source_facets SET (image_count, image_bytes, thumb_count, thumb_bytes) = ${facetCounts("conversation_id")} WHERE kind = 0",
        "UPDATE qq_source_facets SET (image_count, image_bytes, thumb_count, thumb_bytes) = ${facetCounts("sender_id")} WHERE kind = 1",
        """UPDATE qq_source_cache SET dirty = 0, (image_count, image_bytes, thumb_count, thumb_bytes) =
            (SELECT $COUNTS FROM images i WHERE EXISTS (SELECT 1 FROM qq_image_contexts c WHERE c.image_id = i.id))
            WHERE id = 1""",
    )

    /**
     * 读取来源后的增量更新，结果与整体重建一致。[origins]、[links] 是读取前两张表的最大行号，
     * [renamed] 是改了名的会话（0）与发送人（1）：
     * 1. 新来源并入分类，改了名的按全部来源重算；
     * 2. 群名片并入 qq_source_members，重算相关发送人的搜索文本；
     * 3. 新关联投影成图片、会话、发送人，第一次出现的才计入统计。
     */
    fun applyNew(db: SupportSQLiteDatabase, origins: Long, links: Long, renamed: Set<Pair<Int, String>>) {
        db.execSQL("DROP TABLE IF EXISTS temp.qq_new_facets")
        db.execSQL("""CREATE TEMP TABLE qq_new_facets(kind INTEGER NOT NULL, `key` TEXT NOT NULL, name TEXT NOT NULL,
            search_text TEXT NOT NULL, account_key TEXT NOT NULL, chat_type INTEGER NOT NULL, latest INTEGER NOT NULL,
            PRIMARY KEY(kind, `key`))""")
        // NOT INDEXED：只取新增的行，否则会沿键的索引把全部来源走一遍
        FacetKind.entries.forEach { kind ->
            db.execSQL("""INSERT INTO temp.qq_new_facets SELECT ${kind.kind}, ${kind.column}, ${kind.values}
                FROM qq_origins NOT INDEXED WHERE rowid > ? GROUP BY ${kind.column}""", arrayOf<Any>(origins))
        }
        db.execSQL("$INSERT_FACETS SELECT kind, `key`, name, search_text, account_key, chat_type, latest, 0, 0, 0, 0 FROM temp.qq_new_facets")
        db.execSQL("""UPDATE qq_source_facets SET (name, search_text, account_key, chat_type, latest_time) =
            (SELECT max(qq_source_facets.name, n.name), max(qq_source_facets.search_text, n.search_text),
                max(qq_source_facets.account_key, n.account_key), max(qq_source_facets.chat_type, n.chat_type),
                max(qq_source_facets.latest_time, n.latest)
             FROM temp.qq_new_facets n WHERE n.kind = qq_source_facets.kind AND n.`key` = qq_source_facets.`key`)
            WHERE (kind, `key`) IN (SELECT kind, `key` FROM temp.qq_new_facets)""")
        db.execSQL("DROP TABLE IF EXISTS temp.qq_renamed")
        db.execSQL("CREATE TEMP TABLE qq_renamed(kind INTEGER NOT NULL, `key` TEXT NOT NULL, PRIMARY KEY(kind, `key`))")
        renamed.forEach { (kind, key) -> db.execSQL("INSERT OR IGNORE INTO temp.qq_renamed(kind, `key`) VALUES(?, ?)", arrayOf<Any>(kind, key)) }
        FacetKind.entries.forEach { kind ->
            db.execSQL(refresh(kind, "kind = ${kind.kind} AND `key` IN (SELECT `key` FROM temp.qq_renamed WHERE kind = ${kind.kind})"))
        }
        val last = db.long("SELECT COALESCE(MAX(rowid), 0) FROM qq_origins")
        var after = origins
        while (after < last) {
            val upTo = minOf(after + MEMBER_ROWS, last)
            mergeMembers(db, after, upTo)
            after = upTo
        }
        db.execSQL("DROP TABLE IF EXISTS temp.qq_touched")
        db.execSQL("CREATE TEMP TABLE qq_touched(kind INTEGER NOT NULL, `key` TEXT NOT NULL, PRIMARY KEY(kind, `key`))")
        db.execSQL("INSERT INTO temp.qq_touched SELECT kind, `key` FROM temp.qq_renamed WHERE kind = 1")
        db.execSQL("INSERT OR IGNORE INTO temp.qq_touched SELECT kind, `key` FROM temp.qq_new_facets WHERE kind = 1")
        updateSenderSearchText(db, touchedOnly = true)
        db.execSQL("DROP TABLE temp.qq_touched")
        db.execSQL("DROP TABLE temp.qq_renamed")
        db.execSQL("DROP TABLE temp.qq_new_facets")
        db.execSQL("DROP TABLE IF EXISTS temp.qq_new_contexts")
        db.execSQL("""CREATE TEMP TABLE qq_new_contexts(image_id INTEGER NOT NULL, conversation_id INTEGER NOT NULL,
            sender_id INTEGER NOT NULL, PRIMARY KEY(image_id, conversation_id, sender_id))""")
        db.execSQL(NEW_CONTEXTS, arrayOf<Any>(links))
        newCounts.forEach(db::execSQL)
    }

    /** 群名片分段汇总时每段的行数 */
    const val MEMBER_ROWS = 20_000L

    private const val NEW_CONTEXTS = """INSERT OR IGNORE INTO temp.qq_new_contexts SELECT l.image_id, cf.id, sf.id
        FROM image_qq_origins l
        CROSS JOIN qq_origins o ON o.id = l.origin_id
        CROSS JOIN qq_source_facets cf ON cf.kind = 0 AND cf.`key` = o.conversation_key
        CROSS JOIN qq_source_facets sf ON sf.kind = 1 AND sf.`key` = o.sender_key
        WHERE l.rowid > ?
          AND NOT EXISTS (SELECT 1 FROM qq_image_contexts c
              WHERE c.image_id = l.image_id AND c.conversation_id = cf.id AND c.sender_id = sf.id)"""

    /** 新计入的张数或大小 */
    private fun added(kind: (String) -> String, bytes: Boolean, from: String, where: String) =
        "(SELECT " + (if (bytes) "COALESCE(SUM(i.size), 0)" else "COUNT(*)") + " FROM $from WHERE $where AND ${kind("i")})"

    private fun plainImg(row: String) = "(+$row.status = 'active' AND +$row.source_type <> 'chatthumb')"
    private fun plainThumb(row: String) = "(+$row.source_type = 'chatthumb' AND +$row.status = 'thumbnail_trash')"

    private val newCounts: List<String> = run {
        val facetFrom = "temp.qq_new_facet_images x CROSS JOIN images i ON i.id = x.image_id"
        val facetWhere = "x.fid = qq_source_facets.id"
        val cacheFrom = "images i"
        val cacheWhere = """i.id IN (SELECT image_id FROM temp.qq_new_contexts)
            AND NOT EXISTS (SELECT 1 FROM qq_image_contexts c WHERE c.image_id = i.id)"""
        fun additions(from: String, where: String) = listOf(
            "image_count = image_count + " + added(::plainImg, false, from, where),
            "image_bytes = image_bytes + " + added(::plainImg, true, from, where),
            "thumb_count = thumb_count + " + added(::plainThumb, false, from, where),
            "thumb_bytes = thumb_bytes + " + added(::plainThumb, true, from, where),
        ).joinToString(",\n")
        listOf(
            "DROP TABLE IF EXISTS temp.qq_new_facet_images",
            "CREATE TEMP TABLE qq_new_facet_images(fid INTEGER NOT NULL, image_id INTEGER NOT NULL, PRIMARY KEY(fid, image_id))",
            """INSERT OR IGNORE INTO temp.qq_new_facet_images SELECT n.conversation_id, n.image_id FROM temp.qq_new_contexts n
                WHERE NOT EXISTS (SELECT 1 FROM qq_image_contexts c WHERE c.image_id = n.image_id AND c.conversation_id = n.conversation_id)""",
            """INSERT OR IGNORE INTO temp.qq_new_facet_images SELECT n.sender_id, n.image_id FROM temp.qq_new_contexts n
                WHERE NOT EXISTS (SELECT 1 FROM qq_image_contexts c WHERE c.image_id = n.image_id AND c.sender_id = n.sender_id)""",
            "UPDATE qq_source_facets SET ${additions(facetFrom, facetWhere)} WHERE id IN (SELECT fid FROM temp.qq_new_facet_images)",
            "UPDATE qq_source_cache SET ${additions(cacheFrom, cacheWhere)} WHERE id = 1",
            """INSERT OR IGNORE INTO qq_image_contexts(image_id, conversation_id, sender_id)
                SELECT image_id, conversation_id, sender_id FROM temp.qq_new_contexts""",
            "DROP TABLE temp.qq_new_facet_images",
            "DROP TABLE temp.qq_new_contexts",
        )
    }

    /** 清除来源索引后的空状态 */
    val clearDerived: List<String> = listOf(
        "DELETE FROM qq_image_contexts",
        "DELETE FROM qq_source_members",
        "DELETE FROM qq_source_facets",
        ENSURE_CACHE_ROW,
        "UPDATE qq_source_cache SET dirty = 0, image_count = 0, image_bytes = 0, thumb_count = 0, thumb_bytes = 0, complete_read_at = 0 WHERE id = 1",
    )
}
