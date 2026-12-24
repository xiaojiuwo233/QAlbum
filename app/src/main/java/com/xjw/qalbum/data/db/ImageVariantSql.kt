package com.xjw.qalbum.data.db

import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * 图片家族的派生字段，成员的大小、类型或可见状态变化时由触发器重算：
 * - 代表图：图库可见的成员里最大的那张，其余 `variant_hidden = 1`；
 * - `variant_count`：代表图记录家族的版本数，至少 2 个才记；
 * - `variant_bytes`：代表图为整组合计，其余为自身大小，合并显示时按它排序与分组。
 *
 * `+f.status` 让它走家族索引：Android 15 及以下的 SQLite 会改用状态索引，每写一张图都翻遍整个图库。
 */
object ImageVariantSql {

    private fun rep(group: String) =
        "(SELECT f.id FROM images f WHERE f.variant_group = $group AND +f.status = 'active' AND f.source_type <> 'chatthumb' ORDER BY f.size DESC, f.id LIMIT 1)"

    private fun count(group: String) =
        "(SELECT COUNT(*) FROM images f WHERE f.variant_group = $group AND +f.status IN ('active', 'thumbnail_trash'))"

    private fun bytes(group: String) =
        "(SELECT COALESCE(SUM(f.size), 0) FROM images f WHERE f.variant_group = $group AND +f.status IN ('active', 'thumbnail_trash'))"

    private fun hidden(group: String) = "(status = 'active' AND source_type <> 'chatthumb' AND id <> COALESCE(${rep(group)}, id))"
    private fun stackCount(group: String) = "(CASE WHEN id = ${rep(group)} AND ${count(group)} >= 2 THEN ${count(group)} ELSE 0 END)"
    private fun stackBytes(group: String) = "(CASE WHEN id = ${rep(group)} AND ${count(group)} >= 2 THEN ${bytes(group)} ELSE size END)"

    /** 重算一个家族；在触发器里 [group] 为 NEW 或 OLD 的列 */
    private fun recomputeFamily(group: String) =
        "UPDATE images SET variant_hidden = ${hidden(group)}, variant_count = ${stackCount(group)}, " +
            "variant_bytes = ${stackBytes(group)} WHERE variant_group = $group;"

    /** 重算一个家族，家族键为参数 ?1；改家族键时用，触发器不管这种变化 */
    val recomputeGroup: String = recomputeFamily("?1").removeSuffix(";")

    /** 计入版本数与合计大小的状态 */
    private const val VISIBLE = "'active', 'thumbnail_trash'"

    fun createTriggers(db: SupportSQLiteDatabase) {
        // 家族里的第一张不用算，入库时已按自身大小写好
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS image_variants_insert
            AFTER INSERT ON images
            WHEN EXISTS (SELECT 1 FROM images WHERE variant_group = NEW.variant_group AND id <> NEW.id)
            BEGIN ${recomputeFamily("NEW.variant_group")} END""")
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS image_variants_update
            AFTER UPDATE OF status, size, source_type ON images
            WHEN NEW.variant_group IS NOT NULL
              AND (OLD.size IS NOT NEW.size OR OLD.source_type IS NOT NEW.source_type
                   OR (OLD.status IS NOT NEW.status AND (OLD.status IN ($VISIBLE) OR NEW.status IN ($VISIBLE))))
            BEGIN ${recomputeFamily("NEW.variant_group")} END""")
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS image_variants_delete
            AFTER DELETE ON images WHEN OLD.variant_group IS NOT NULL
            BEGIN ${recomputeFamily("OLD.variant_group")} END""")
        // 不属于任何家族的图，大小就是自身大小
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS image_plain_bytes_update
            AFTER UPDATE OF size ON images WHEN NEW.variant_group IS NULL AND NEW.variant_bytes IS NOT NEW.size
            BEGIN UPDATE images SET variant_bytes = NEW.size WHERE id = NEW.id; END""")
    }
}
