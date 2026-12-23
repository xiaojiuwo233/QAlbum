package com.xjw.qalbum.data.db

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xjw.qalbum.TestDatabase
import com.xjw.qalbum.data.db.dao.CleanupDao
import com.xjw.qalbum.data.db.dao.TrashUnit
import com.xjw.qalbum.data.db.entity.OriginalBackupEntity
import com.xjw.qalbum.data.db.entity.QuarantineEntity
import com.xjw.qalbum.domain.model.SourceSort
import com.xjw.qalbum.data.paging.GridIndex
import com.xjw.qalbum.data.paging.gridIndex
import com.xjw.qalbum.familyPaths
import com.xjw.qalbum.data.paging.ids
import com.xjw.qalbum.imageRow
import com.xjw.qalbum.md5
import com.xjw.qalbum.domain.model.dayGroup
import com.xjw.qalbum.domain.model.dayKey
import com.xjw.qalbum.domain.model.sizeBucketId
import com.xjw.qalbum.domain.model.sizeBucketSection
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 回收站页的查询：同一次删除的各版本为一格，排序、筛选与分组计数一致 */
@RunWith(AndroidJUnit4::class)
class RecycleBinQueryTest {
    @get:Rule val database = TestDatabase()
    private val db get() = database.db
    private val now = 1_760_000_000_000L
    private val day = 24L * 60 * 60 * 1000
    private var families = 0

    @Test
    fun eachDeletionIsOneTileRepresentedByItsLargestFile() = runBlocking {
        // 旧图片整组（3 天前）、一张缩略图（今天）、一张原图（昨天）
        val old = trashGroup("旧图片", now - 3 * day, "chatimg" to 200_000L, "chatraw" to 2_000_000L, "chatthumb" to 20_000L)
        val thumb = trashGroup("QQ 缩略图", now, "chatthumb" to 30_000L)
        val single = trashGroup("用户批量删除", now - day, "chatraw" to 500_000L)
        // 还在移入途中的记录不显示
        trashGroup("旧图片", now, "chatraw" to 9_000_000L, state = "pending")

        val byTime = units(SourceSort.DATE_DESC)
        assertEquals(listOf(thumb.rep, single.rep, old.rep), byTime.map { it.image.id })
        val oldUnit = byTime.last()
        assertEquals("chatraw", oldUnit.image.sourceType)
        assertEquals(3, oldUnit.files)
        assertEquals(2_220_000L, oldUnit.bytes)
        assertEquals("旧图片", oldUnit.reason)
        assertEquals(listOf(old.rep, single.rep, thumb.rep), units(SourceSort.SIZE_DESC).map { it.image.id })
        assertEquals(listOf(thumb.rep, single.rep, old.rep), units(SourceSort.SIZE_ASC).map { it.image.id })
        // 选中代表图，大小按整组合计
        assertEquals(CleanupDao.QuarantineStatsRow(2, 2_250_000L), db.cleanupDao().total(RecycleBinSql.trashTotal(listOf(old.rep, thumb.rep))))

        // 按原因筛选；原因统计按组
        assertEquals(listOf(old.rep), units(SourceSort.DATE_DESC, listOf("旧图片")).map { it.image.id })
        val reasons = db.cleanupDao().observeTrashReasons().first().associate { it.reason to it.count }
        assertEquals(mapOf("旧图片" to 1, "QQ 缩略图" to 1, "用户批量删除" to 1), reasons)

        // 一组里的各个版本，大的在前
        assertEquals(listOf("chatraw", "chatimg", "chatthumb"), db.cleanupDao().trashUnits(RecycleBinSql.trashMembers(old.group)).map { it.image.sourceType })

        // 清空只清到确认时最后一条，之后才移入的留着
        val last = db.cleanupDao().lastQuarantineId()
        val before = db.cleanupDao().listQuarantinePaged(0, 100, last)
        val later = trashGroup("旧图片", now, "chatraw" to 1_000L)
        assertEquals(before, db.cleanupDao().listQuarantinePaged(0, 100, last))
        assertTrue(db.cleanupDao().listQuarantinePaged(0, 100).any { it.imageId == later.rep })
    }

    @Test
    fun groupCountsAndSectionSelectionAgree() = runBlocking {
        val today = trashGroup("QQ 缩略图", now, "chatthumb" to 30_000L)
        val todayToo = trashGroup("QQ 缩略图", now - 1_000, "chatthumb" to 40_000L)
        val earlier = trashGroup("旧图片", now - 3 * day, "chatimg" to 200_000L, "chatraw" to 2_000_000L)

        val days = index(SourceSort.DATE_DESC)
        assertEquals(mapOf(dayKey(now) to 2, dayKey(now - 3 * day) to 1), days.counts)
        assertEquals(listOf(today.rep, todayToo.rep), days.idsIn(dayKey(now)))
        // 按大小分组用整组合计：2.2 MB 那组在「2 MB」
        assertEquals(listOf(earlier.rep), index(SourceSort.SIZE_DESC).idsIn(sizeBucketId(2_200_000L)))
        // 筛选后计数与全选都只算这一类
        val filtered = index(SourceSort.DATE_DESC, listOf("QQ 缩略图"))
        assertEquals(mapOf(dayKey(now) to 2), filtered.counts)
        assertEquals(listOf(today.rep, todayToo.rep), filtered.ids.asList())
    }

    @Test
    fun originalsListByCompressionTimeAndOriginalSize() = runBlocking {
        val small = backup(createdAt = now - day, originalSize = 1_000_000L)
        val large = backup(createdAt = now - 2 * day, originalSize = 5_000_000L)
        // 已经删掉备份的不算
        backup(createdAt = now, originalSize = 9_000_000L, kept = false)

        assertEquals(listOf(small, large), db.ids(RecycleBinSql.backupIndex(SourceSort.DATE_DESC)))
        assertEquals(listOf(large, small), db.ids(RecycleBinSql.backupIndex(SourceSort.SIZE_DESC)))
        val units = db.cleanupDao().backupUnits(RecycleBinSql.backupUnits(listOf(large, small)))
        assertEquals(mapOf(small to 1_000_000L, large to 5_000_000L), units.associate { it.image.id to it.originalSize })
        assertEquals(CleanupDao.QuarantineStatsRow(1, 5_000_000L), db.cleanupDao().total(RecycleBinSql.backupTotal(listOf(large))))
    }

    // ---- 数据 ----

    private data class Group(val rep: Long, val group: String)

    /** 一次删除的一组文件，返回最大的那张的 id */
    private suspend fun trashGroup(
        reason: String, at: Long, vararg files: Pair<String, Long>, state: String = "ready",
    ): Group {
        val paths = familyPaths(md5(++families))
        val token = "group-$families"
        var rep = 0L
        var top = -1L
        files.forEach { (type, size) ->
            val path = when (type) {
                "chatimg" -> paths[0]
                "chatraw" -> paths[1]
                else -> paths[2]
            }
            val id = db.imageDao().insert(imageRow(path, type, size, at - 100 * day, "quarantined"))
            db.cleanupDao().insertQuarantineAll(
                listOf(
                    QuarantineEntity(
                        imageId = id, originalPath = path, quarantinePath = "/data/trash/${families}_$id", thumbnailPath = null,
                        reason = reason, size = size, quarantinedAt = at, expiresAt = at + 30 * day, state = state,
                        groupId = token, fileCount = files.size,
                    ),
                ),
            )
            if (size > top) {
                top = size
                rep = id
            }
        }
        return Group(rep, token)
    }

    private suspend fun backup(createdAt: Long, originalSize: Long, kept: Boolean = true): Long {
        val path = familyPaths(md5(++families))[1]
        val id = db.imageDao().insert(imageRow(path, "chatraw", originalSize / 3, createdAt - 100 * day, optimized = 1))
        db.originalBackupDao().insert(
            OriginalBackupEntity(
                imageId = id, path = path, backupPath = if (kept) "/data/backup/$id" else null, originalSize = originalSize,
                originalMtime = createdAt - 100 * day, originalWidth = 100, originalHeight = 100, compressedSize = originalSize / 3,
                compressedWidth = 100, compressedHeight = 100, createdAt = createdAt, expiresAt = createdAt + 30 * day, state = "ready",
            ),
        )
        return id
    }

    /** 网格的内容：先取清单，再按 id 取这些格子 */
    private suspend fun units(sort: SourceSort, reasons: List<String>? = null): List<TrashUnit> {
        val ids = db.ids(RecycleBinSql.trashIndex(sort, reasons))
        val units = db.cleanupDao().trashUnits(RecycleBinSql.trashUnits(ids)).associateBy { it.image.id }
        return ids.map(units::getValue)
    }

    private suspend fun index(sort: SourceSort, reasons: List<String>? = null): GridIndex =
        db.gridIndex(RecycleBinSql.trashIndex(sort, reasons)) { value ->
            if (sort.byDate) dayGroup(value) else sizeBucketId(value).let { it to sizeBucketSection(it) }
        }
}
