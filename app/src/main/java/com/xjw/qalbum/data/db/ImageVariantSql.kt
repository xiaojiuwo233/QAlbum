package com.xjw.qalbum.data.db

import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * 图片家族（同一张 QQ 图片的原图 / 预览图 / 缩略图）的派生字段维护。
 *
 * 家族键 `variant_group` 由路径算出（见 QqCachePaths.familyKey）。家族成员的大小 / 类型变化，或者状态在
 * 「看得到」（active、thumbnail_trash）与「看不到」之间变化时，触发器重算这个家族（成员通常 2~4 个）；
 * 看不到的几种状态之间互相变化（移入回收站、恢复中途的那几步）不影响结果，不重算：
 * - 代表图：在图库可见的成员（active 且非缩略图）里最大的那张；其余可见成员 `variant_hidden = 1`；
 * - 代表图记录家族现存版本数（缩略图也算在内，≥2 个版本才记）；
 * - `variant_bytes` 是合并显示时这张图的大小：代表图为全部版本合计，其余（含不属于任何家族的图）为自身大小，
 *   按大小排序与分组都用它。
 */
object ImageVariantSql {

    private fun rep(group: String) =
        "(SELECT f.id FROM images f WHERE f.variant_group = $group AND f.status = 'active' AND f.source_type <> 'chatthumb' ORDER BY f.size DESC, f.id LIMIT 1)"

    private fun count(group: String) =
        "(SELECT COUNT(*) FROM images f WHERE f.variant_group = $group AND f.status IN ('active', 'thumbnail_trash'))"

    private fun bytes(group: String) =
        "(SELECT COALESCE(SUM(f.size), 0) FROM images f WHERE f.variant_group = $group AND f.status IN ('active', 'thumbnail_trash'))"

    private fun hidden(group: String) = "(status = 'active' AND source_type <> 'chatthumb' AND id <> COALESCE(${rep(group)}, id))"
    private fun stackCount(group: String) = "(CASE WHEN id = ${rep(group)} AND ${count(group)} >= 2 THEN ${count(group)} ELSE 0 END)"
    private fun stackBytes(group: String) = "(CASE WHEN id = ${rep(group)} AND ${count(group)} >= 2 THEN ${bytes(group)} ELSE size END)"

    /** 重算一个家族（在触发器里 [group] 为 NEW / OLD 的列，子查询对整条语句只算一次） */
    private fun recomputeFamily(group: String) =
        "UPDATE images SET variant_hidden = ${hidden(group)}, variant_count = ${stackCount(group)}, " +
            "variant_bytes = ${stackBytes(group)} WHERE variant_group = $group;"

    /** 重算一个家族，家族键是参数 ?1（成员换了家族时用：触发器只管状态 / 大小 / 类型的变化） */
    val recomputeGroup: String = recomputeFamily("?1").removeSuffix(";")

    /** 家族重算会看的状态（[count]、[bytes] 算的就是这两种） */
    private const val VISIBLE = "'active', 'thumbnail_trash'"

    fun createTriggers(db: SupportSQLiteDatabase) {
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS image_variants_insert
            AFTER INSERT ON images WHEN NEW.variant_group IS NOT NULL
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
        // 不属于任何家族的图：合并显示时的大小就是自身大小（入库时通常已写好，触发器兜底）
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS image_plain_bytes_insert
            AFTER INSERT ON images WHEN NEW.variant_group IS NULL AND NEW.variant_bytes IS NOT NEW.size
            BEGIN UPDATE images SET variant_bytes = NEW.size WHERE id = NEW.id; END""")
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS image_plain_bytes_update
            AFTER UPDATE OF size ON images WHEN NEW.variant_group IS NULL AND NEW.variant_bytes IS NOT NEW.size
            BEGIN UPDATE images SET variant_bytes = NEW.size WHERE id = NEW.id; END""")
    }
}
