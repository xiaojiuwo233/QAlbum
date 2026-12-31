package com.xjw.qalbum.service.cleanup

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xjw.qalbum.TestDatabase
import com.xjw.qalbum.TestSettings
import com.xjw.qalbum.familyPaths
import com.xjw.qalbum.imageRow
import com.xjw.qalbum.md5
import com.xjw.qalbum.service.cleanup.rules.CleanupRule
import com.xjw.qalbum.service.cleanup.rules.ScheduledCleanup
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 定时清理：只执行选中的规则，没有文件访问时跳过，并记下结果 */
@RunWith(AndroidJUnit4::class)
class ScheduledCleanupTest {
    @get:Rule val database = TestDatabase()
    @get:Rule val testSettings = TestSettings()
    private val db get() = database.db
    private val settings get() = testSettings.repository
    private val now = 1_760_000_000_000L
    private val day = 24L * 60 * 60 * 1000
    private val calls = mutableListOf<Call>()
    private var families = 0

    private data class Call(val ids: List<Long>, val title: String, val linkedVersions: Boolean)

    private fun cleanup(accessError: String? = null, denied: Int = 0) = ScheduledCleanup(
        settings, db,
        accessError = { accessError },
        trash = { ids, title, linked ->
            calls += Call(ids, title, linked)
            PictureDeleteResult(selectedProcessed = ids.size - denied) + PictureDeleteResult.skipped(SkipReason.DENIED, denied)
        },
    )

    @Test
    fun runsOnlySelectedRulesWithTheirCurrentOptions() = runBlocking {
        val oldThumb = insert(family()[2], "chatthumb", "thumbnail_trash", 20_000, age = 40)
        val recentThumb = insert(family()[2], "chatthumb", "thumbnail_trash", 30_000, age = 10)
        val (img, raw) = family()
        insert(img, "chatimg", "active", 200_000, age = 3 * 365)
        val oldPicture = insert(raw, "chatraw", "active", 2_000_000, age = 3 * 365)

        // 只选了缩略图（30 天前）：旧图片不动，只处理缩略图本身
        settings.setScheduledCleanupRule(CleanupRule.Thumbnails.id, true)
        settings.setCleanupRuleParam(CleanupRule.Thumbnails.id, 30)
        val first = cleanup().run(now)
        assertEquals(listOf(Call(listOf(oldThumb), CleanupRule.Thumbnails.title, false)), calls)
        assertEquals(1, first.moved)
        assertTrue(settings.scheduledCleanupLast.first()!!.endsWith("QQ 缩略图 1 张"))

        // 改成「全部」并加选旧图片：缩略图都算，旧图片按整张图处理
        calls.clear()
        settings.setCleanupRuleParam(CleanupRule.Thumbnails.id, 0)
        settings.setScheduledCleanupRule(CleanupRule.OldPictures.id, true)
        val second = cleanup().run(now)
        assertEquals(
            listOf(
                Call(listOf(oldThumb, recentThumb), CleanupRule.Thumbnails.title, false),
                Call(listOf(oldPicture), CleanupRule.OldPictures.title, true),
            ),
            calls.map { it.copy(ids = it.ids.sorted()) },
        )
        assertEquals(3, second.moved)
        // 整张图的大小含预览图
        assertEquals(50_000L + 2_200_000L, second.bytes)
    }

    @Test
    fun skipsWithoutRulesOrFileAccess() = runBlocking {
        insert(family()[2], "chatthumb", "thumbnail_trash", 20_000, age = 40)
        // 没选规则：什么都不做，也不记结果
        assertEquals(0, cleanup().run(now).moved)
        assertNull(settings.scheduledCleanupLast.first())

        settings.setScheduledCleanupRule(CleanupRule.Thumbnails.id, true)
        val skipped = cleanup(accessError = "文件访问未授权").run(now)
        assertEquals("文件访问未授权", skipped.skipped)
        assertTrue(calls.isEmpty())
        assertTrue(settings.scheduledCleanupLast.first()!!.endsWith("未执行：文件访问未授权"))
    }

    /** 有符合条件的图但没移走，要说明原因，不能说没有符合条件的图片 */
    @Test
    fun tellsWhyMatchingPicturesWereNotMoved() = runBlocking {
        settings.setScheduledCleanupRule(CleanupRule.Thumbnails.id, true)
        assertEquals("没有符合条件的图片", cleanup().run(now).text)
        repeat(3) { insert(family()[2], "chatthumb", "thumbnail_trash", 20_000, age = 40) }
        assertTrue(cleanup(denied = 3).run(now).text.endsWith("失败：${SkipReason.DENIED.text}"))
        val some = cleanup(denied = 1).run(now)
        assertEquals(2, some.moved)
        assertTrue(some.text.endsWith("QQ 缩略图 2 张；1 张未处理：${SkipReason.DENIED.text}"))
    }

    private fun family(): List<String> = familyPaths(md5(++families))

    private suspend fun insert(path: String, sourceType: String, status: String, size: Long, age: Int): Long =
        db.imageDao().insert(imageRow(path, sourceType, size, now - age * day, status, width = 1000, height = 800))
}
