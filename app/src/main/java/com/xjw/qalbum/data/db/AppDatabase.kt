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
import com.xjw.qalbum.data.db.entity.QqSourceFacetEntity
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

/** 主数据库。每次改表结构都要递增版本并写迁移：没有覆盖到的版本宁可报错，也不能清掉用户的数据 */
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
        QqSourceFacetEntity::class,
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

        /** 启动时据此判断是否需要升级 */
        const val VERSION = 34

        /**
         * v28–v32：图片表去掉能由路径算出的三列（v32 起已没有），换成翻页与统计用的索引；聊天来源改用整数编号，名称只存一份，
         * 图片出现在哪些消息里由家族键直接查出。v29–v32 与 v28 只有索引和这三列不同。v33 只换触发器
         */
        private fun rebuild(from: Int) = object : Migration(from, VERSION) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 删掉的页先不清零、不搬动，否则要多写几倍
                val secureDelete = db.long("PRAGMA secure_delete")
                db.long("PRAGMA secure_delete = 0")
                db.long("PRAGMA auto_vacuum = 2")
                db.names("trigger").forEach { db.execSQL("DROP TRIGGER `$it`") }
                if (from < 32) rebuildImages(db)
                if (from < 33) rebuildSources(db)
                createTriggers(db)

                // 空页随这次提交还给系统；太多时要写很久，留给「精简数据库」
                if (db.long("PRAGMA freelist_count") <= MAX_FREE_PAGES) db.long("PRAGMA auto_vacuum = 1")
                db.long("PRAGMA secure_delete = $secureDelete")
            }
        }

        private fun rebuildImages(db: SupportSQLiteDatabase) {
            db.names("index", "AND tbl_name = 'images' AND sql IS NOT NULL").forEach { db.execSQL("DROP INDEX `$it`") }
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
            db.copy("images", "id", "精简图片索引", "INSERT INTO images_new($columns) SELECT $columns FROM images WHERE")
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
            // 1.0 之前的回收站记录没有组号，各自成一组
            db.execSQL("UPDATE quarantine SET group_id = 'single-' || id WHERE group_id IS NULL")
        }

        private fun rebuildSources(db: SupportSQLiteDatabase) {
            val facetColumns = "kind, `key`, name, account_key, chat_type, image_count, image_bytes, thumb_count, thumb_bytes, latest_time"
            db.execSQL(
                "CREATE TABLE `facets_new` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `kind` INTEGER NOT NULL, `key` TEXT NOT NULL, `name` TEXT NOT NULL, " +
                    "`account_key` TEXT NOT NULL, `chat_type` INTEGER NOT NULL, `image_count` INTEGER NOT NULL, `image_bytes` INTEGER NOT NULL, " +
                    "`thumb_count` INTEGER NOT NULL, `thumb_bytes` INTEGER NOT NULL, `latest_time` INTEGER NOT NULL)",
            )
            db.execSQL("DROP INDEX `index_qq_source_facets_kind_key`")
            db.execSQL("CREATE UNIQUE INDEX `index_qq_source_facets_kind_key` ON `facets_new` (`kind`, `key`)")
            db.execSQL("INSERT INTO facets_new(id, $facetColumns) SELECT id, $facetColumns FROM qq_source_facets")
            // 读取中途退出时可能还没建分类
            listOf("conversation" to "MAX(chat_type)", "sender" to "0").forEachIndexed { kind, (of, chatType) ->
                db.execSQL("""INSERT INTO facets_new($facetColumns)
                    SELECT $kind, ${of}_key, MAX(${of}_name), MAX(account_key), $chatType, 0, 0, 0, 0, MAX(message_time) FROM qq_origins
                    WHERE ${of}_key IN (SELECT DISTINCT ${of}_key FROM qq_origins WHERE ${of}_key NOT IN (SELECT `key` FROM facets_new WHERE kind = $kind))
                    GROUP BY ${of}_key""")
            }

            db.execSQL(
                "CREATE TABLE `origins_new` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `message_key` INTEGER NOT NULL, `conversation_id` INTEGER NOT NULL, " +
                    "`sender_id` INTEGER NOT NULL, `chat_type` INTEGER NOT NULL, `message_time` INTEGER NOT NULL, `seen_at` INTEGER NOT NULL, " +
                    "`pic_type` INTEGER NOT NULL, `pic_sub_type` INTEGER NOT NULL, `sent_original` INTEGER NOT NULL, `family` INTEGER)",
            )
            // 原来的标识是十六进制文本，取前 16 位换成整数（见 messageKey）
            val messageKey = (1..16).joinToString(" | ") { "(instr('123456789abcdef', substr(o.id, $it, 1)) << ${64 - it * 4})" }
            db.copy("qq_origins", "o.rowid", "精简聊天来源", """INSERT INTO origins_new
                SELECT o.rowid, $messageKey, c.id, s.id, o.chat_type, o.message_time, o.seen_at, o.pic_type, o.pic_sub_type, o.sent_original, o.family
                FROM qq_origins o CROSS JOIN facets_new c ON c.kind = 0 AND c.`key` = o.conversation_key
                CROSS JOIN facets_new s ON s.kind = 1 AND s.`key` = o.sender_key WHERE""")
            for ((table, column) in listOf("qq_origin_families" to "`family` INTEGER", "qq_origin_paths" to "`path` TEXT")) {
                val name = column.substringBefore(' ')
                db.execSQL("CREATE TABLE `${table}_new` ($column NOT NULL, `origin_id` INTEGER NOT NULL, PRIMARY KEY($name, `origin_id`))")
                db.execSQL("INSERT INTO ${table}_new(rowid, $name, origin_id) SELECT t.rowid, t.$name, o.rowid FROM $table t CROSS JOIN qq_origins o ON o.id = t.origin_id")
            }
            DatabaseUpgrade.report("建立聊天来源索引")
            for (table in listOf("image_qq_origins", "qq_origin_families", "qq_origin_paths", "qq_origins", "qq_source_facets")) db.execSQL("DROP TABLE $table")
            db.execSQL("ALTER TABLE facets_new RENAME TO qq_source_facets")
            db.execSQL("ALTER TABLE origins_new RENAME TO qq_origins")
            db.execSQL("CREATE UNIQUE INDEX `index_qq_origins_message_key` ON `qq_origins` (`message_key`)")
            db.execSQL("CREATE INDEX `index_qq_origins_sender_id` ON `qq_origins` (`sender_id`)")
            db.execSQL(
                "CREATE INDEX `index_qq_origins_family_pic_type_pic_sub_type_chat_type_message_time_conversation_id_sender_id` ON `qq_origins` " +
                    "(`family`, `pic_type`, `pic_sub_type`, `chat_type`, `message_time`, `conversation_id`, `sender_id`)",
            )
            for (table in listOf("qq_origin_families", "qq_origin_paths")) {
                db.execSQL("ALTER TABLE ${table}_new RENAME TO $table")
                db.execSQL("CREATE INDEX `index_${table}_origin_id` ON `$table` (`origin_id`)")
            }
            db.execSQL("CREATE TABLE `accounts_new` (`account_key` TEXT NOT NULL, `display_name` TEXT NOT NULL, `imported_at` INTEGER NOT NULL, PRIMARY KEY(`account_key`))")
            db.execSQL("INSERT INTO accounts_new SELECT account_key, display_name, imported_at FROM qq_source_accounts")
            db.execSQL("DROP TABLE qq_source_accounts")
            db.execSQL("ALTER TABLE accounts_new RENAME TO qq_source_accounts")
        }

        /** 按行号分段搬表，只为显示进度；[insert] 以 WHERE 结尾 */
        private fun SupportSQLiteDatabase.copy(table: String, rowid: String, label: String, insert: String) {
            val last = long("SELECT MAX(rowid) FROM $table")
            for (after in 0 until last step COPY_ROWS) {
                DatabaseUpgrade.report(label, after, last)
                execSQL("$insert $rowid > $after AND $rowid <= ${after + COPY_ROWS}")
            }
        }

        private const val COPY_ROWS = 50_000L

        /** 512 MB */
        private const val MAX_FREE_PAGES = 128 * 1024

        private fun SupportSQLiteDatabase.names(type: String, where: String = ""): List<String> =
            query("SELECT name FROM sqlite_master WHERE type = '$type' $where").use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

        /** Room 不负责的触发器 */
        private fun createTriggers(db: SupportSQLiteDatabase) {
            QqSourceStatsSql.createTriggers(db)
            ImageVariantSql.createTriggers(db)
        }

        val creationCallback = object : Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL(QqSourceStatsSql.ENSURE_CACHE_ROW)
                createTriggers(db)
            }

            /** 写入都走这个连接；默认的 2 MB 缓存不够成批写入用 */
            override fun onOpen(db: SupportSQLiteDatabase) = db.execSQL("PRAGMA cache_size = -8000")
        }

        /** 公开版从 v28 起，更早的不支持升级 */
        fun allMigrations(): List<Migration> = (28 until VERSION).map(::rebuild)

        /** 在升级弹窗里显示升到哪一版 */
        private fun reporting(migration: Migration): Migration = object : Migration(migration.startVersion, migration.endVersion) {
            override fun migrate(db: SupportSQLiteDatabase) {
                DatabaseUpgrade.report("升级数据库 $startVersion → $endVersion")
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
                // 不配置 destructive 回退，原因见类注释
                .build()
        }
    }
}
