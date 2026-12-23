package com.xjw.qalbum.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xjw.qalbum.familyPaths
import com.xjw.qalbum.qq.QqCachePaths
import com.xjw.qalbum.service.cleanup.rules.CleanupRule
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
        assertEquals((FIRST_PUBLISHED + 1..AppDatabase.VERSION).toList(), migrations.map { it.endVersion })
    }

    @Test
    fun migrate29To30_pagesTheGalleryFromAnIndex() {
        val name = "migration-29-30"
        val (img, raw) = familyPaths("0123456789abcdef0123456789abcdef")
        helper.createDatabase(name, 29).use { db ->
            image(db, 1, raw)
            image(db, 2, img)
        }
        helper.runMigrationsAndValidate(name, 30, true, AppDatabase.MIGRATION_29_30).use { db ->
            assertEquals(2L, scalarLong(db, "SELECT COUNT(*) FROM images WHERE size = 100 AND mtime = 1000 AND status = 'active'"))
            // 翻页取 id 只读索引、不排序
            for (key in listOf("mtime", "variant_bytes")) {
                val plan = plan(db, "SELECT id FROM images WHERE variant_hidden = 0 AND status = 'active' ORDER BY $key DESC, id DESC")
                assertTrue(plan, "COVERING INDEX index_images_variant_hidden_status_$key" in plan && "TEMP B-TREE" !in plan)
            }
            // 规则的查询不走它：要看索引里没有的信息，按时间顺序逐张回表更慢
            val rule = plan(db, "SELECT i.* FROM images i WHERE ${CleanupRule.PICTURE} ORDER BY i.mtime DESC, i.id DESC")
            assertFalse(rule, "index_images_variant_hidden" in rule)
        }
    }

    @Test
    fun migrate28To29_carriesMessageInfoInTheFamilyIndex() {
        val name = "migration-28-29"
        helper.createDatabase(name, 28).use { db ->
            db.execSQL("INSERT INTO qq_source_accounts VALUES('a', '账号', 1, 1)")
            db.execSQL(
                """INSERT INTO qq_origins(id, account_key, conversation_key, conversation_name, chat_type, sender_key, sender_name,
                    member_name, message_time, md5, seen_at, pic_type, pic_sub_type, sent_original, family)
                    VALUES('o', 'a', 'g', '群', 2, 's', '人', '', 1000, 'm', 5, 2000, 1, 0, 42)""",
            )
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

    /** 按路径算出家族键的一行图片 */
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
