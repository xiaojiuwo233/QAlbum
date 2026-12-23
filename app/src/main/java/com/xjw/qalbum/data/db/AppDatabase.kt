package com.xjw.qalbum.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.xjw.qalbum.data.db.dao.CleanupDao
import com.xjw.qalbum.data.db.dao.CleanupRuleDao
import com.xjw.qalbum.data.db.dao.OriginalBackupDao
import com.xjw.qalbum.data.db.dao.QqSourceDao
import com.xjw.qalbum.data.db.dao.VideoDao
import com.xjw.qalbum.data.db.entity.QqAutoArchiveEntity
import com.xjw.qalbum.data.db.entity.QqSourceAccountEntity
import com.xjw.qalbum.data.db.entity.QqOriginEntity
import com.xjw.qalbum.data.db.entity.QqOriginFamilyEntity
import com.xjw.qalbum.data.db.entity.QqOriginPathEntity
import com.xjw.qalbum.data.db.entity.QqReadMarkEntity
import com.xjw.qalbum.data.db.entity.QqPreviewCheckEntity
import com.xjw.qalbum.data.db.entity.ImageQqOriginEntity
import com.xjw.qalbum.data.db.entity.QqSourceFacetCacheEntity
import com.xjw.qalbum.data.db.entity.QqSourceCacheEntity
import com.xjw.qalbum.data.db.entity.QqImageContextEntity
import com.xjw.qalbum.data.db.entity.QqSourceMemberEntity
import com.xjw.qalbum.data.db.dao.DirSnapshotDao
import com.xjw.qalbum.data.db.dao.ImageDao
import com.xjw.qalbum.data.db.entity.DirSnapshotEntity
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.data.db.entity.OriginalBackupEntity
import com.xjw.qalbum.data.db.entity.QuarantineEntity
import com.xjw.qalbum.data.db.entity.VideoEntity

/**
 * QAlbum 主数据库
 *
 * - 版本管理：每次 schema 变更递增 version，并写显式 Migration —— 真机已有几十万行数据，
 *   任何版本跳变都必须保数据，未覆盖的跳变宁可 fail-fast 抛异常也不允许静默清库。
 * - 只保存扫描得到的文件信息、归档、回收站、原图压缩记录、聊天来源与视频。
 */
@Database(
    entities = [
        ImageEntity::class,
        QuarantineEntity::class,
        OriginalBackupEntity::class,
        DirSnapshotEntity::class,
        QqSourceAccountEntity::class,
        QqOriginEntity::class,
        QqOriginPathEntity::class,
        QqOriginFamilyEntity::class,
        ImageQqOriginEntity::class,
        QqSourceFacetCacheEntity::class,
        QqSourceCacheEntity::class,
        QqImageContextEntity::class,
        QqSourceMemberEntity::class,
        QqAutoArchiveEntity::class,
        QqReadMarkEntity::class,
        QqPreviewCheckEntity::class,
        VideoEntity::class,
    ],
    version = AppDatabase.VERSION,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun imageDao(): ImageDao
    abstract fun cleanupDao(): CleanupDao
    abstract fun originalBackupDao(): OriginalBackupDao
    abstract fun cleanupRuleDao(): CleanupRuleDao
    abstract fun dirSnapshotDao(): DirSnapshotDao
    abstract fun qqSourceDao(): QqSourceDao
    abstract fun videoDao(): VideoDao

    companion object {

        const val DB_NAME = "qalbum.db"

        /** 当前数据库版本（启动时据此判断要不要显示升级进度） */
        const val VERSION = 32

        /**
         * v28 → v29：来源表按家族键的索引带上图片类型、会话类型与消息时间，按聊天内容判断的规则只读这个索引。
         * 建索引在内存里排序，一两百万条来源在手机上约几十秒。
         */
        val MIGRATION_28_29 = object : Migration(28, 29) {
            override fun migrate(db: SupportSQLiteDatabase) {
                DatabaseUpgrade.report("整理聊天来源索引")
                db.execSQL("DROP INDEX IF EXISTS `index_qq_origins_family`")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_qq_origins_family_pic_type_pic_sub_type_chat_type_message_time` " +
                        "ON `qq_origins` (`family`, `pic_type`, `pic_sub_type`, `chat_type`, `message_time`)",
                )
            }
        }

        /**
         * v29、v30、v31 → v32：图片表去掉能由路径算出的三列，换成翻页与统计各自合用的索引；来源表去掉没有查询用的两个索引。
         * v30、v31 没有发布过，与 v29 只有图片表的索引不同，都在这里重建。
         */
        private fun rebuildImages(from: Int) = object : Migration(from, 32) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 删掉的页不清零、先不搬动，不然要多写几倍
                val secureDelete = db.long("PRAGMA secure_delete")
                db.long("PRAGMA secure_delete = 0")
                db.long("PRAGMA auto_vacuum = 2")
                db.names("trigger").forEach { db.execSQL("DROP TRIGGER `$it`") }
                db.names("index", "AND tbl_name = 'images' AND sql IS NOT NULL").forEach { db.execSQL("DROP INDEX `$it`") }
                db.execSQL("DROP INDEX IF EXISTS `index_qq_origins_account_key`")
                db.execSQL("DROP INDEX IF EXISTS `index_image_qq_origins_origin_id`")

                db.execSQL(
                    "CREATE TABLE `images_new` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `path` TEXT NOT NULL, `source_type` TEXT NOT NULL, " +
                        "`size` INTEGER NOT NULL, `variant_group` INTEGER, `variant_hidden` INTEGER NOT NULL DEFAULT 0, `variant_count` INTEGER NOT NULL DEFAULT 0, " +
                        "`variant_bytes` INTEGER NOT NULL DEFAULT 0, `mtime` INTEGER NOT NULL, `date_bucket` INTEGER NOT NULL DEFAULT 0, " +
                        "`first_seen` INTEGER NOT NULL, `last_seen` INTEGER NOT NULL, `mime` TEXT NOT NULL, `width` INTEGER NOT NULL, `height` INTEGER NOT NULL, " +
                        "`is_animated` INTEGER NOT NULL, `status` TEXT NOT NULL, `is_protected` INTEGER NOT NULL, `optimized` INTEGER NOT NULL DEFAULT 0, `deleted_at` INTEGER)",
                )
                // 路径索引边搬边建：搬完再建要把全部路径放进内存排序
                db.execSQL("CREATE UNIQUE INDEX `index_images_path` ON `images_new` (`path`)")
                val columns = "id, path, source_type, size, variant_group, variant_hidden, variant_count, variant_bytes, mtime, date_bucket, first_seen, " +
                    "last_seen, mime, width, height, is_animated, status, is_protected, optimized, deleted_at"
                val last = db.long("SELECT MAX(id) FROM images")
                for (after in 0 until last step COPY_ROWS) {
                    DatabaseUpgrade.report("精简图片索引", after, last)
                    db.execSQL("INSERT INTO images_new($columns) SELECT $columns FROM images WHERE id > $after AND id <= ${after + COPY_ROWS}")
                }
                DatabaseUpgrade.report("建立图片索引")
                db.execSQL("DROP TABLE images")
                db.execSQL("ALTER TABLE images_new RENAME TO images")
                for (key in listOf("variant_group", "status")) db.execSQL("CREATE INDEX `index_images_$key` ON `images` (`$key`)")
                for (key in listOf("mtime", "variant_bytes")) {
                    db.execSQL("CREATE INDEX `index_images_variant_hidden_status_$key` ON `images` (`variant_hidden`, `status`, `$key`)")
                }
                db.execSQL(
                    "CREATE INDEX `index_images_stats` ON `images` (`status`, `source_type`, `mtime`, " +
                        "`variant_hidden`, `is_protected`, `date_bucket`, `size`, `variant_bytes`, `deleted_at`)",
                )
                createTriggers(db)
                // 1.0 之前移入回收站的记录没有组号：各自成一组，照样能看到、恢复和到期清理
                db.execSQL("UPDATE quarantine SET group_id = 'single-' || id WHERE group_id IS NULL")

                // 空页随这次提交还给系统；太多时要写很久，留给「精简数据库」
                if (db.long("PRAGMA freelist_count") <= MAX_FREE_PAGES) db.long("PRAGMA auto_vacuum = 1")
                db.long("PRAGMA secure_delete = $secureDelete")
            }
        }

        private const val COPY_ROWS = 50_000L

        /** 512 MB */
        private const val MAX_FREE_PAGES = 128 * 1024

        private fun SupportSQLiteDatabase.names(type: String, where: String = ""): List<String> =
            query("SELECT name FROM sqlite_master WHERE type = '$type' $where").use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

        /**
         * 关联触发器：图片入库、改路径（恢复）、改家族键（发送图片缓存并进原图那一家等）时，关联到家族键相同的消息
         * （qq_origins.family 与 qq_origin_families），以及路径记在 qq_origin_paths 里的少数消息。
         * 移入回收站时路径改成内部路径，不用关联（关联本来就在；在回收站期间新读到的消息，恢复改回原路径时再关联）；
         * 以前这一步对每张图都把几十条消息重新试插一遍，移入回收站时数据库写入慢十几倍。
         */
        internal fun createQqSourceLinkTriggers(db: SupportSQLiteDatabase) {
            val origins = """SELECT id FROM qq_origins WHERE family = NEW.variant_group
                UNION SELECT origin_id FROM qq_origin_families WHERE family = NEW.variant_group
                UNION SELECT origin_id FROM qq_origin_paths WHERE path = NEW.path"""
            listOf(
                "INSERT" to "",
                "UPDATE OF path" to "WHEN OLD.path IS NOT NEW.path AND NEW.path NOT LIKE 'qalbum-internal://%'",
                "UPDATE OF variant_group" to "WHEN NEW.variant_group IS NOT OLD.variant_group",
            ).forEachIndexed { index, (operation, condition) ->
                db.execSQL("""CREATE TRIGGER IF NOT EXISTS link_qq_image_origin_$index
                    AFTER $operation ON images $condition BEGIN
                    INSERT OR IGNORE INTO image_qq_origins(image_id, origin_id) SELECT NEW.id, id FROM ($origins);
                    END""")
            }
        }

        /** Room 不负责的触发器：新建数据库时与重建图片表后建上 */
        private fun createTriggers(db: SupportSQLiteDatabase) {
            createQqSourceLinkTriggers(db)
            QqSourceStatsSql.createTriggers(db)
            ImageVariantSql.createTriggers(db)
        }

        val creationCallback = object : Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL(QqSourceStatsSql.ENSURE_CACHE_ROW)
                createTriggers(db)
            }

            /** 写入都走这个连接：默认的 2 MB 缓存在成批写入时不够，改过的页要反复写出去再读回来 */
            override fun onOpen(db: SupportSQLiteDatabase) = db.execSQL("PRAGMA cache_size = -8000")
        }

        /** 全部迁移，按版本顺序。公开版从 v28 起，更早的不再支持升级 */
        fun allMigrations(): List<Migration> = listOf(MIGRATION_28_29) + (29..31).map(::rebuildImages)

        /** 每个迁移开始时报告升级到哪一版（升级弹窗里显示），具体步骤由迁移自己细报 */
        private fun reporting(migration: Migration): Migration = object : Migration(migration.startVersion, migration.endVersion) {
            override fun migrate(db: SupportSQLiteDatabase) {
                DatabaseUpgrade.report("升级数据库（$startVersion → $endVersion）")
                migration.migrate(db)
            }
        }

        fun build(context: Context): AppDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                AppDatabase::class.java,
                DB_NAME,
            )
                .addMigrations(*allMigrations().map(::reporting).toTypedArray())
                .addCallback(creationCallback)
                // 刻意不配置任何 destructive 回退：未覆盖的版本跳变（含降级）宁可 fail-fast
                // 抛异常，也不允许静默清掉 200w 行索引与「已清理」统计（quarantine 被清后
                // 回收站文件会成为无法恢复的孤儿）。新增版本必须同步补显式 Migration。
                .build()
        }
    }
}
