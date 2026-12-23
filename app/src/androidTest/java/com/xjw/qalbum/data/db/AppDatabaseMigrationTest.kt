package com.xjw.qalbum.data.db

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xjw.qalbum.appContext
import com.xjw.qalbum.data.db.dao.QqContent
import com.xjw.qalbum.data.db.dao.QqScopeIds
import com.xjw.qalbum.data.db.dao.QqScopeSql
import com.xjw.qalbum.familyPaths
import com.xjw.qalbum.qq.QqCachePaths
import com.xjw.qalbum.domain.model.SourceSort
import com.xjw.qalbum.service.cleanup.rules.CleanupRule
import com.xjw.qalbum.service.cleanup.rules.RuleSql
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 数据库升级：每个版本都有迁移，各次迁移保留用户数据、补齐新列与触发器，结果与 Room 的表结构一致 */
@RunWith(AndroidJUnit4::class)
class AppDatabaseMigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun migrationEdgesCoverEveryPublishedVersion() {
        val migrations = AppDatabase.allMigrations()
        assertEquals((FIRST_PUBLISHED until AppDatabase.VERSION).toList(), migrations.map { it.startVersion })
        assertTrue(migrations.all { step -> step.endVersion == AppDatabase.VERSION || migrations.any { it.startVersion == step.endVersion } })
    }

    @Test
    fun migrateTo32_rebuildsImagesAndKeepsEverythingLinked() {
        for (migration in AppDatabase.allMigrations().filter { it.endVersion == 32 }) {
            val name = "migration-${migration.startVersion}-32"
            val (img, raw) = familyPaths("0123456789abcdef0123456789abcdef")
            helper.createDatabase(name, migration.startVersion).use { db ->
                oldTriggers(db)
                image(db, 1, raw)
                image(db, 7, img)
                account(db)
                origin(db, "o", QqCachePaths.familyKey(raw)!!)
                for (id in listOf(1, 7)) db.execSQL("INSERT OR IGNORE INTO image_qq_origins VALUES($id, 'o')")
                // 1.0 之前的回收站记录没有组号
                for (group in listOf("NULL", "NULL", "'a'")) {
                    db.execSQL("INSERT INTO quarantine(image_id, original_path, quarantine_path, reason, size, quarantined_at, expires_at, state, group_id) " +
                        "VALUES((SELECT COALESCE(MAX(image_id), 0) + 1 FROM quarantine), '/a', '/b', '', 1, 1, 1, 'ready', $group)")
                }
            }
            helper.runMigrationsAndValidate(name, 32, true, migration).use { db ->
                assertEquals(2L, scalarLong(db, "SELECT COUNT(*) FROM images WHERE path IN ('$raw', '$img') AND size = 100 AND mtime = 1000 AND status = 'active'"))
                assertEquals(2L, scalarLong(db, "SELECT COUNT(*) FROM image_qq_origins l JOIN images i ON i.id = l.image_id"))
                assertEquals(3L, scalarLong(db, "SELECT COUNT(DISTINCT group_id) FROM quarantine"))
                // 触发器与新建的库一样；之后入库的图照常并进家族、关联消息，编号接着往后
                assertEquals(freshTriggers(), triggers(db))
                val thumb = familyPaths("0123456789abcdef0123456789abcdef")[2]
                db.execSQL("""INSERT INTO images(path, source_type, size, variant_group, variant_bytes, mtime, first_seen, last_seen, mime, width, height,
                    is_animated, status, is_protected) VALUES('$thumb', 'chatthumb', 5, ${QqCachePaths.familyKey(thumb)}, 5, 1, 1, 1, '', 1, 1, 0, 'thumbnail_trash', 0)""")
                assertEquals(8L, scalarLong(db, "SELECT image_id FROM image_qq_origins ORDER BY image_id DESC"))
                assertEquals(205L, scalarLong(db, "SELECT MAX(variant_bytes) FROM images WHERE variant_count = 3"))
                assertEquals(1L, scalarLong(db, "PRAGMA auto_vacuum"))
                assertEquals(0L, scalarLong(db, "PRAGMA freelist_count"))
                checkPlans(db)
            }
        }
    }

    /** 图库翻页与统计只读索引：索引里少一列，就要把每张图从表里取一遍 */
    private fun checkPlans(db: SupportSQLiteDatabase) {
        for (key in listOf("mtime", "variant_bytes")) {
            val plan = plan(db, "SELECT id FROM images WHERE variant_hidden = 0 AND status = 'active' ORDER BY $key DESC, id DESC")
            assertTrue(plan, "COVERING INDEX index_images_variant_hidden_status_$key" in plan && "TEMP B-TREE" !in plan)
        }
        // 规则的查询不走翻页的索引：要看索引里没有的信息，按时间顺序逐张回表更慢
        val rule = plan(db, "SELECT i.* FROM images i WHERE ${CleanupRule.PICTURE} ORDER BY i.mtime DESC, i.id DESC")
        assertFalse(rule, "index_images_variant_hidden" in rule)

        val day = 24L * 60 * 60 * 1000
        val rules = listOf(CleanupRule.Thumbnails, CleanupRule.OldPictures, CleanupRule.TimeRange(0, day, "")).flatMap { r ->
            val part = r.where(r.defaultOption, 400 * day)
            listOf(RuleSql.stats(part, r.scope), RuleSql.days(part, r.scope)) + SourceSort.entries.map { RuleSql.index(part, r.scope, it) }
        }
        val statistics = listOf(
            "SELECT source_type, COUNT(*), SUM(size) FROM images WHERE status = 'active' AND source_type <> 'chatthumb' GROUP BY source_type",
            "SELECT COUNT(*), SUM(size) FROM images WHERE source_type = 'chatthumb' AND status = 'thumbnail_trash'",
            "SELECT COUNT(*), SUM(size) FROM images WHERE status = 'deleted' AND deleted_at >= 1",
            "SELECT date_bucket, COUNT(*) FROM images WHERE status = 'active' AND source_type <> 'chatthumb' AND variant_hidden = 0 GROUP BY date_bucket",
        )
        // 全部来源与图多的群
        val sources = QqContent.entries.flatMap { content ->
            SourceSort.entries.flatMap { sort ->
                listOf(QqScopeIds(), QqScopeIds(conversationId = 1), QqScopeIds(senderId = 1)).map { QqScopeSql.index(it, content, sort, stacked = true, count = 5_000) }
            }
        }
        for (sql in statistics + (rules + sources).map { it.sql.replace("?", "1") }) {
            val plan = plan(db, sql)
            assertTrue("$sql\n$plan", "COVERING INDEX index_images_stats" in plan)
        }
    }

    @Test
    fun migrate28To29_carriesMessageInfoInTheFamilyIndex() {
        val name = "migration-28-29"
        helper.createDatabase(name, 28).use { db ->
            account(db)
            origin(db, "o", family = 42)
        }
        helper.runMigrationsAndValidate(name, 29, true, AppDatabase.MIGRATION_28_29).use { db ->
            // 来源原样保留
            assertEquals(1L, scalarLong(db, "SELECT COUNT(*) FROM qq_origins WHERE id = 'o' AND family = 42 AND pic_type = 2000 AND seen_at = 5"))
            val indexes = db.query("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'qq_origins'").use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0)) }
            }
            assertFalse(indexes.toString(), "index_qq_origins_family" in indexes)
            // 按家族键看图片类型、会话类型、消息时间只读索引，不回表
            val plan = plan(
                db,
                "SELECT 1 FROM qq_origins o WHERE o.family = 42 AND (o.pic_type = 2000 OR o.pic_sub_type = 1 OR o.chat_type <> 2 OR o.message_time >= 5)",
            )
            assertTrue(plan, plan.contains("COVERING INDEX index_qq_origins_family_pic_type_pic_sub_type_chat_type_message_time"))
        }
    }

    private fun account(db: SupportSQLiteDatabase) = db.execSQL("INSERT INTO qq_source_accounts VALUES('a', '账号', 1, 1)")

    private fun origin(db: SupportSQLiteDatabase, id: String, family: Long) = db.execSQL(
        """INSERT INTO qq_origins(id, account_key, conversation_key, conversation_name, chat_type, sender_key, sender_name,
            member_name, message_time, md5, seen_at, pic_type, pic_sub_type, sent_original, family)
            VALUES('$id', 'a', 'g', '群', 2, 's', '人', '', 1000, 'm', 5, 2000, 1, 0, $family)""",
    )

    /** 旧版本里引用图片表的触发器（Room 的表结构文件里没有触发器） */
    private fun oldTriggers(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TRIGGER image_plain_bytes_insert AFTER INSERT ON images WHEN NEW.variant_bytes IS NOT NEW.size " +
            "BEGIN UPDATE images SET variant_bytes = NEW.size WHERE id = NEW.id; END")
        AppDatabase.createQqSourceLinkTriggers(db)
        QqSourceStatsSql.createTriggers(db)
    }

    private fun triggers(db: SupportSQLiteDatabase): Map<String, String> = db.query("SELECT name, sql FROM sqlite_master WHERE type = 'trigger'").use { c ->
        buildMap { while (c.moveToNext()) put(c.getString(0), c.getString(1)) }
    }

    private fun freshTriggers(): Map<String, String> =
        Room.inMemoryDatabaseBuilder(appContext, AppDatabase::class.java).addCallback(AppDatabase.creationCallback).build().run {
            triggers(openHelper.writableDatabase).also { close() }
        }

    /** 按路径算出家族键的一行图片（v31 及以前的表） */
    private fun image(db: SupportSQLiteDatabase, id: Long, path: String) {
        val family = QqCachePaths.familyKey(path)?.toString() ?: "NULL"
        db.execSQL(
            """INSERT INTO images(id, path, filename, parent_dir, source_type, cache_key, variant_group, size, mtime, first_seen,
                last_seen, mime, width, height, is_animated, status, is_protected)
            VALUES($id, '$path', '${path.substringAfterLast('/')}', '/c', 'chatraw', 'k$id', $family, 100, 1000, 1000, 1000,
                'image/jpeg', 10, 10, 0, 'active', 0)""",
        )
    }

    private fun plan(db: SupportSQLiteDatabase, sql: String): String = db.query("EXPLAIN QUERY PLAN $sql").use { c ->
        buildList { while (c.moveToNext()) add(c.getString(3)) }.joinToString()
    }

    private fun scalarLong(db: SupportSQLiteDatabase, sql: String): Long =
        db.query(sql).use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.getLong(0)
        }

    private companion object {
        /** 1.0.0 的数据库版本 */
        const val FIRST_PUBLISHED = 28
    }
}
