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
import com.xjw.qalbum.qq.messageKey
import com.xjw.qalbum.qq.opaqueKey
import com.xjw.qalbum.domain.model.SourceSort
import com.xjw.qalbum.service.cleanup.rules.CleanupRule
import com.xjw.qalbum.service.cleanup.rules.RuleSql
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 数据库升级：每个版本都能升到当前版本，保留数据，结果与新建的库一致 */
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
    fun everyVersionKeepsPicturesAndSourcesAndMatchesAFreshDatabase() {
        for (migration in AppDatabase.allMigrations().filter { it.startVersion < 33 }) {
            val from = migration.startVersion
            val name = "migration-$from"
            val md5 = "0123456789abcdef0123456789abcdef"
            val (img, raw, thumb) = familyPaths(md5)
            val odd = "/odd"
            helper.createDatabase(name, from).use { db ->
                oldTriggers(db)
                db.execSQL("INSERT INTO qq_source_accounts VALUES('a', '账号', 1, 1)")
                // 群的分类已经建好，发送人与私聊的还没有
                db.execSQL("INSERT INTO qq_source_facets(id, kind, `key`, name, search_text, account_key, chat_type, image_count, image_bytes, thumb_count, thumb_bytes, latest_time) " +
                    "VALUES(7, 0, 'g', '群', '群', 'a', 2, 2, 200, 0, 0, 1000)")
                // 标识是 opaqueKey，前 16 位换成整数
                origin(db, opaqueKey("m1"), "g", 2, "s", QqCachePaths.md5Family(md5)!!)
                origin(db, opaqueKey("m2"), "p", 1, "s", family = 42)
                db.execSQL("INSERT INTO qq_origin_families VALUES(43, '${opaqueKey("m2")}')")
                db.execSQL("INSERT INTO qq_origin_paths VALUES('$odd', '${opaqueKey("m2")}')")
                db.execSQL("INSERT INTO qq_read_marks VALUES('a', 'group_msg_table', 9, 5)")
                image(db, from, 1, raw)
                image(db, from, 7, img)
                db.execSQL("INSERT INTO qq_image_contexts VALUES(1, 7, 8)")
                // 1.0 之前的回收站记录没有组号，v32 已经补上
                for (group in if (from < 32) listOf("NULL", "NULL", "'a'") else listOf("'b'", "'c'", "'a'")) {
                    db.execSQL("INSERT INTO quarantine(image_id, original_path, quarantine_path, reason, size, quarantined_at, expires_at, state, group_id) " +
                        "VALUES((SELECT COALESCE(MAX(image_id), 0) + 1 FROM quarantine), '/a', '/b', '', 1, 1, 1, 'ready', $group)")
                }
            }
            helper.runMigrationsAndValidate(name, AppDatabase.VERSION, true, migration).use { db ->
                assertEquals(2L, scalarLong(db, "SELECT COUNT(*) FROM images WHERE path IN ('$raw', '$img') AND size = 100 AND mtime = 1000 AND status = 'active'"))
                assertEquals(3L, scalarLong(db, "SELECT COUNT(DISTINCT group_id) FROM quarantine"))
                assertEquals(1L, scalarLong(db, "SELECT COUNT(*) FROM qq_read_marks m JOIN qq_source_accounts a ON a.account_key = m.account_key"))
                // 已有的分类编号不变，缺的补上；消息按编号引用它们，标识与重新读取时算出的一样
                assertEquals(1L, scalarLong(db, """SELECT COUNT(*) FROM qq_origins o JOIN qq_source_facets s ON s.id = o.sender_id AND s.kind = 1 AND s.name = '人'
                    WHERE o.message_key = ${messageKey("m1")} AND o.conversation_id = 7 AND o.chat_type = 2 AND o.pic_type = 2000 AND o.pic_sub_type = 1
                      AND o.seen_at = 5 AND o.message_time = 1000"""))
                assertEquals(1L, scalarLong(db, """SELECT COUNT(*) FROM qq_origins o JOIN qq_source_facets c ON c.id = o.conversation_id AND c.`key` = 'p' AND c.chat_type = 1
                    JOIN qq_origin_families f ON f.origin_id = o.id AND f.family = 43 JOIN qq_origin_paths p ON p.origin_id = o.id AND p.path = '$odd'
                    WHERE o.message_key = ${messageKey("m2")}"""))
                // 触发器与新建的库一样，之后入库的图照常并进家族、找到消息
                assertEquals(freshTriggers(), triggers(db))
                db.execSQL("""INSERT INTO images(path, source_type, size, variant_group, variant_bytes, mtime, first_seen, last_seen, mime, width, height,
                    is_animated, status, is_protected) VALUES('$thumb', 'chatthumb', 5, ${QqCachePaths.familyKey(thumb)}, 5, 1, 1, 1, '', 1, 1, 0, 'thumbnail_trash', 0)""")
                assertEquals(1L, scalarLong(db, "SELECT COUNT(*) FROM qq_image_contexts WHERE image_id = 8 AND conversation_id = 7"))
                assertEquals(205L, scalarLong(db, "SELECT MAX(variant_bytes) FROM images WHERE variant_count = 3"))
                assertEquals(1L, scalarLong(db, "PRAGMA auto_vacuum"))
                assertEquals(0L, scalarLong(db, "PRAGMA freelist_count"))
                checkPlans(db)
            }
        }
    }

    @Test
    fun version33OnlyGetsNewTriggers() {
        val (_, raw) = familyPaths("0123456789abcdef0123456789abcdef")
        helper.createDatabase("migration-33", 33).use { db ->
            db.execSQL("CREATE TRIGGER image_variants_insert AFTER INSERT ON images BEGIN SELECT 1; END")
            image(db, 33, 1, raw)
        }
        val migration = AppDatabase.allMigrations().single { it.startVersion == 33 }
        helper.runMigrationsAndValidate("migration-33", AppDatabase.VERSION, true, migration).use { db ->
            assertEquals(1L, scalarLong(db, "SELECT COUNT(*) FROM images WHERE path = '$raw'"))
            assertEquals(freshTriggers(), triggers(db))
            checkPlans(db)
        }
    }

    /** 清单与统计只读索引，索引里少一列就要逐张查表 */
    private fun checkPlans(db: SupportSQLiteDatabase) {
        // 触发器重算家族只能走家族索引，否则每写一张图都要翻遍图库
        val family = plan(db, ImageVariantSql.recomputeGroup.replace("?1", "1"))
        assertTrue(family, "index_images_status" !in family && "index_images_stats" !in family)
        for (sort in SourceSort.entries) {
            val plan = plan(db, TimelineSql.index(sort, stacked = true).sql)
            assertTrue(plan, "COVERING INDEX index_images_variant_hidden_status_${if (sort.byDate) "mtime" else "variant_bytes"}" in plan && "TEMP B-TREE" !in plan)
        }
        // 规则的查询不走图库的索引，否则要按时间顺序逐张查表
        // 规则里逐张查的部分只能按家族、路径或编号找，不能每张都把统计索引翻一遍
        for (each in CleanupRule.listed + CleanupRule.chat) {
            val part = each.where(each.defaultOption, now = 0)
            val lookups = plan(db, RuleSql.stats(part, each.scope).sql.replace("?", "1")).split(", ").filter { "SEARCH p " in it || "SEARCH m " in it }
            assertTrue("${each.id}: $lookups", lookups.none { "index_images_stats" in it || "index_images_status" in it })
        }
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
        ) + SourceSort.entries.map { TimelineSql.index(it, stacked = false).sql }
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
        // 按家族找消息只读索引
        val messages = plan(db, "SELECT conversation_id, sender_id FROM qq_origins o WHERE o.family = 42 AND (o.pic_type = 2000 OR o.pic_sub_type = 1 OR o.chat_type <> 2 OR o.message_time >= 5)")
        assertTrue(messages, "COVERING INDEX index_qq_origins_family" in messages)
    }

    private fun origin(db: SupportSQLiteDatabase, id: String, conversation: String, chatType: Int, sender: String, family: Long) = db.execSQL(
        """INSERT INTO qq_origins(id, account_key, conversation_key, conversation_name, chat_type, sender_key, sender_name,
            member_name, message_time, md5, seen_at, pic_type, pic_sub_type, sent_original, family)
            VALUES('$id', 'a', '$conversation', '名称', $chatType, '$sender', '人', '', 1000, 'm', 5, 2000, 1, 0, $family)""",
    )

    /** 旧版本里引用这些表的触发器 */
    private fun oldTriggers(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TRIGGER image_plain_bytes_insert AFTER INSERT ON images WHEN NEW.variant_bytes IS NOT NEW.size " +
            "BEGIN UPDATE images SET variant_bytes = NEW.size WHERE id = NEW.id; END")
        db.execSQL("CREATE TRIGGER link_qq_image_origin_0 AFTER INSERT ON images " +
            "BEGIN INSERT OR IGNORE INTO image_qq_origins(image_id, origin_id) SELECT NEW.id, id FROM qq_origins WHERE family = NEW.variant_group; END")
    }

    private fun triggers(db: SupportSQLiteDatabase): Map<String, String> = db.query("SELECT name, sql FROM sqlite_master WHERE type = 'trigger'").use { c ->
        buildMap { while (c.moveToNext()) put(c.getString(0), c.getString(1)) }
    }

    private fun freshTriggers(): Map<String, String> =
        Room.inMemoryDatabaseBuilder(appContext, AppDatabase::class.java).addCallback(AppDatabase.creationCallback).build().run {
            triggers(openHelper.writableDatabase).also { close() }
        }

    private fun image(db: SupportSQLiteDatabase, version: Int, id: Long, path: String) {
        // v32 起没有能由路径算出的三列
        val (columns, values) = if (version < 32) "filename, parent_dir, cache_key, " to "'${path.substringAfterLast('/')}', '/c', 'k$id', " else "" to ""
        db.execSQL(
            """INSERT INTO images(${columns}id, path, source_type, variant_group, size, variant_bytes, mtime, first_seen, last_seen, mime, width, height, is_animated, status, is_protected)
            VALUES(${values}$id, '$path', 'chatraw', ${QqCachePaths.familyKey(path)}, 100, 100, 1000, 1000, 1000, 'image/jpeg', 10, 10, 0, 'active', 0)""",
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
