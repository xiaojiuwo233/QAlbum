package com.xjw.qalbum.qq

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xjw.qalbum.ACCOUNT
import com.xjw.qalbum.TestDatabase
import com.xjw.qalbum.addOrigins
import com.xjw.qalbum.data.db.entity.QqAutoArchiveEntity
import com.xjw.qalbum.data.db.entity.QqReadMarkEntity
import com.xjw.qalbum.exec
import com.xjw.qalbum.familyPaths
import com.xjw.qalbum.imageRow
import com.xjw.qalbum.int
import com.xjw.qalbum.linkSources
import com.xjw.qalbum.long
import com.xjw.qalbum.md5
import com.xjw.qalbum.qqOrigin
import com.xjw.qalbum.service.cleanup.rules.CleanupRule
import com.xjw.qalbum.service.cleanup.rules.RuleSql
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class QqSourceIndexClearerTest {
    @get:Rule val database = TestDatabase("source-clear-test.db")
    private val db get() = database.db
    private val photo = md5(1)

    @Test
    fun clearsChildrenInBatchesAndKeepsImagesAndArchiveRules() = runBlocking {
        val image = seed()
        val before = db.imageDao().getById(image)
        val counts = mutableListOf<Pair<Long, Long>>()
        val labels = mutableListOf<String>()
        QqSourceIndexClearer(db).clear { label, done, total ->
            assertFalse("Progress must run between committed batches", db.inTransaction())
            labels += label
            if (label != "释放空间") counts += done to total
        }

        assertTrue(counts.first().second > 30_000)
        assertEquals(0L, counts.first().first)
        assertEquals(counts.last().second, counts.last().first)
        assertTrue(counts.zipWithNext().all { (a, b) -> b.first - a.first in 0L..10_000L })
        // 删完把空间还给系统，之后回到自动回收
        assertEquals("释放空间", labels.last())
        assertEquals(1, db.int("PRAGMA auto_vacuum"))
        assertEquals(0, db.int("PRAGMA freelist_count"))
        assertEmptyIndex()
        assertEquals(before, db.imageDao().getById(image))
        assertEquals(1, db.int("SELECT COUNT(*) FROM qq_auto_archive"))

        // 清空后重新读取的来源能关联到已有的图片
        db.addOrigins(qqOrigin("next", photo))
        db.linkSources()
        assertEquals(1, db.int("SELECT COUNT(*) FROM qq_image_contexts WHERE image_id = $image"))
        assertEquals(1L, db.long("SELECT image_count FROM qq_source_cache WHERE id = 1"))
    }

    @Test
    fun interruptedClearCanResumeWithoutReusingReadMarks() = runBlocking {
        val image = seed()
        val paths = db.int("SELECT COUNT(*) FROM qq_origin_paths")
        val error = runCatching {
            QqSourceIndexClearer(db).clear { label, _, _ ->
                if (label == "清除消息来源" && db.int("SELECT COUNT(*) FROM qq_origin_paths") < paths) {
                    throw CancellationException("Interrupted between batches")
                }
            }
        }.exceptionOrNull()
        assertTrue(error is CancellationException)
        // 列表已经空了；没有读完整的账号，剩下的也不会自动再整理出来
        assertEquals(0, db.qqSourceDao().markedAccounts())
        assertEquals(0L, db.long("SELECT SUM(image_count) FROM qq_source_facets"))
        assertEquals(listOf(1L, 0L), db.query("SELECT dirty, image_count FROM qq_source_cache", null).use { it.moveToFirst(); listOf(it.getLong(0), it.getLong(1)) })
        // 关联只删了一半时，「聊天记录已删除」什么也不列
        db.imageDao().insert(imageRow(familyPaths(md5(2))[1], "chatraw", mtime = 1))
        assertEquals(emptyList<Long>(), db.cleanupRuleDao().ids(RuleSql.ids(CleanupRule.DeletedChats.where(0, 2_000))))
        assertTrue(db.int("SELECT COUNT(*) FROM qq_origins") > 0)
        assertEquals(image, db.imageDao().getById(image)!!.id)

        QqSourceIndexClearer(db).clear { _, _, _ -> }
        assertEmptyIndex()
    }

    private suspend fun seed(): Long {
        val sources = db.qqSourceDao()
        (1..6_001).map { qqOrigin("o$it", photo, "g${it % 8}", "s${it % 13}", others = listOf(md5(3)), paths = familyPaths(photo)) }
            .chunked(500).forEach { db.addOrigins(*it.toTypedArray()) }
        val image = db.imageDao().insert(imageRow(familyPaths(photo)[1], "chatraw", archived = true))
        db.linkSources()
        sources.setCompleteReadAt(1_000)
        sources.putReadMarks(listOf(QqReadMarkEntity(ACCOUNT, "group_msg_table", 6_001, 1_000)))
        sources.addAutoArchive(QqAutoArchiveEntity("group", "sender", "Keep rule", 1_000))
        return image
    }

    private fun assertEmptyIndex() {
        listOf("qq_read_marks", "qq_image_contexts", "qq_source_members", "qq_origin_paths", "qq_origin_families", "qq_origins",
            "qq_source_facets", "qq_source_accounts").forEach { table ->
            assertEquals(table, 0, db.int("SELECT COUNT(*) FROM $table"))
        }
        db.query("SELECT dirty, image_count, image_bytes, thumb_count, thumb_bytes, complete_read_at FROM qq_source_cache WHERE id = 1", null).use {
            assertTrue(it.moveToFirst())
            (0 until it.columnCount).forEach { column -> assertEquals(0L, it.getLong(column)) }
        }
    }
}
