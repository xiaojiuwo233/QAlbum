package com.xjw.qalbum.data.db

import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * 来源统计的 SQL，图片与 QQ 缩略图分开统计。
 *
 * - 图片出现过的会话与发送人记在 qq_image_contexts：图片入库、改路径、改家族键时由触发器补上，读到新消息后由 QqSourceStatsBuilder 补上；
 * - 没标脏时，各分类的张数与大小由触发器随它和图片增减；标脏后停止，由 [recount] 一次算完。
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

    fun createTriggers(db: SupportSQLiteDatabase) {
        createContextTriggers(db)
        // 图片第一次出现在这个会话、这个发送人、任何来源里时才计入
        fun added(kind: (String) -> String, bytes: Boolean) =
            "(SELECT ${kind("i")}${if (bytes) " * i.size" else ""} FROM images i WHERE i.id = NEW.image_id)"
        val additions = listOf(
            "image_count = image_count + " + added(::img, false),
            "image_bytes = image_bytes + " + added(::img, true),
            "thumb_count = thumb_count + " + added(::thumb, false),
            "thumb_bytes = thumb_bytes + " + added(::thumb, true),
        ).joinToString(", ")
        // `+` 让它按图片查，否则会翻遍这个发送人的全部图片
        fun first(where: String) = "NOT EXISTS (SELECT 1 FROM qq_image_contexts WHERE image_id = NEW.image_id AND $where)"
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS qq_stats_context_insert
            AFTER INSERT ON qq_image_contexts WHEN $CLEAN
            BEGIN
              UPDATE qq_source_facets SET $additions WHERE id = NEW.conversation_id
                AND ${first("+conversation_id = NEW.conversation_id AND sender_id <> NEW.sender_id")};
              UPDATE qq_source_facets SET $additions WHERE id = NEW.sender_id
                AND ${first("+sender_id = NEW.sender_id AND conversation_id <> NEW.conversation_id")};
              UPDATE qq_source_cache SET $additions WHERE id = 1
                AND ${first("(conversation_id <> NEW.conversation_id OR sender_id <> NEW.sender_id)")};
            END""")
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

    /**
     * 图片入库、改路径、改家族键时，找出带着它的家族或路径的消息。
     * 移入回收站时换成的内部路径不用找，否则每张图都要把几十条消息再查一遍
     */
    private fun createContextTriggers(db: SupportSQLiteDatabase) {
        listOf(
            "INSERT" to "",
            "UPDATE OF path" to "WHEN OLD.path IS NOT NEW.path AND NEW.path NOT LIKE 'qalbum-internal://%'",
            "UPDATE OF variant_group" to "WHEN NEW.variant_group IS NOT OLD.variant_group",
        ).forEachIndexed { index, (operation, condition) ->
            db.execSQL("""CREATE TRIGGER IF NOT EXISTS qq_image_contexts_$index
                AFTER $operation ON images $condition
                BEGIN
                  INSERT INTO qq_image_contexts(image_id, conversation_id, sender_id) SELECT NEW.id, conversation_id, sender_id FROM (
                    SELECT conversation_id, sender_id FROM qq_origins WHERE family = NEW.variant_group
                    UNION SELECT o.conversation_id, o.sender_id FROM qq_origin_families f
                      CROSS JOIN qq_origins o ON o.id = f.origin_id WHERE f.family = NEW.variant_group
                    UNION SELECT o.conversation_id, o.sender_id FROM qq_origin_paths p
                      CROSS JOIN qq_origins o ON o.id = p.origin_id WHERE p.path = NEW.path
                    EXCEPT SELECT conversation_id, sender_id FROM qq_image_contexts WHERE image_id = NEW.id);
                END""")
        }
    }

    // ---- 读到新消息后补上（见 QqSourceStatsBuilder） ----

    private const val PROJECT = "INSERT OR IGNORE INTO qq_image_contexts(image_id, conversation_id, sender_id) SELECT i.id, o.conversation_id, o.sender_id"

    /** 回收站里的图恢复时由触发器补 */
    private const val PRESENT = "i.status NOT IN ('deleted', 'quarantined')"

    /** 编号在 (?, ?] 的图片，按家族找消息 */
    const val PROJECT_IMAGES = """$PROJECT FROM images i CROSS JOIN qq_origins o ON o.family = i.variant_group
        WHERE i.id > ? AND i.id <= ? AND $PRESENT"""

    /** 编号在 (?, ?] 的消息，按家族找图片。按图片排好再写，顺着索引快近一倍 */
    const val PROJECT_ORIGINS = """$PROJECT FROM qq_origins o CROSS JOIN images i ON i.variant_group = o.family
        WHERE o.id > ? AND o.id <= ? AND $PRESENT ORDER BY i.id"""

    /** 消息里另记的家族 */
    const val PROJECT_FAMILIES = """$PROJECT FROM qq_origin_families f CROSS JOIN images i ON i.variant_group = f.family
        CROSS JOIN qq_origins o ON o.id = f.origin_id WHERE f.rowid > ? AND f.rowid <= ? AND $PRESENT"""

    /** 消息里另记的路径 */
    const val PROJECT_PATHS = """$PROJECT FROM qq_origin_paths p CROSS JOIN images i ON i.path = p.path
        CROSS JOIN qq_origins o ON o.id = p.origin_id WHERE p.rowid > ? AND p.rowid <= ? AND $PRESENT"""

    /** 张数与大小；用 + 号避开状态索引 */
    private const val COUNTS = """COALESCE(SUM(+i.status = 'active' AND +i.source_type <> 'chatthumb'), 0),
        COALESCE(SUM(CASE WHEN +i.status = 'active' AND +i.source_type <> 'chatthumb' THEN i.size ELSE 0 END), 0),
        COALESCE(SUM(+i.source_type = 'chatthumb' AND +i.status = 'thumbnail_trash'), 0),
        COALESCE(SUM(CASE WHEN +i.source_type = 'chatthumb' AND +i.status = 'thumbnail_trash' THEN i.size ELSE 0 END), 0)"""

    /** 一个分类的计数，内存里只放这一类的图片 id */
    private fun facetCounts(column: String) = """(SELECT $COUNTS FROM images i
        WHERE i.id IN (SELECT image_id FROM qq_image_contexts WHERE $column = qq_source_facets.id))"""

    /** 按当前状态重算计数并清除脏标记。必须在一个事务里，期间触发器还没恢复，分开做会漏掉变化 */
    val recount: List<String> = listOf(
        "UPDATE qq_source_facets SET (image_count, image_bytes, thumb_count, thumb_bytes) = ${facetCounts("conversation_id")} WHERE kind = 0",
        "UPDATE qq_source_facets SET (image_count, image_bytes, thumb_count, thumb_bytes) = ${facetCounts("sender_id")} WHERE kind = 1",
        """UPDATE qq_source_cache SET dirty = 0, (image_count, image_bytes, thumb_count, thumb_bytes) =
            (SELECT $COUNTS FROM images i WHERE EXISTS (SELECT 1 FROM qq_image_contexts c WHERE c.image_id = i.id))
            WHERE id = 1""",
    )

    /** 清除来源索引前先归零，列表随即变空；标脏后触发器不再维护，[complete_read_at] 归零让「聊天记录已删除」停用 */
    val zero: List<String> = listOf(
        "UPDATE qq_source_facets SET image_count = 0, image_bytes = 0, thumb_count = 0, thumb_bytes = 0",
        "UPDATE qq_source_cache SET dirty = 1, image_count = 0, image_bytes = 0, thumb_count = 0, thumb_bytes = 0, complete_read_at = 0 WHERE id = 1",
    )
}
