package com.xjw.qalbum.service.indexer

import com.xjw.qalbum.data.db.dao.ImageDao.ScanRow
import com.xjw.qalbum.domain.model.FileInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 目录里的文件与库里的行比对 */
class FileClassifierTest {

    private val dir = "/sd/chatpic/chatimg/abc"

    private fun file(name: String, size: Long = 100, mtime: Long = 1_000_000) = FileInfo(
        path = "$dir/$name",
        name = name,
        size = size,
        lastModified = mtime,
    )

    private fun row(
        name: String,
        id: Long,
        size: Long = 100,
        mtime: Long = 1_000_000,
        lastSeen: Long = 1_500_000,
        status: String = "active",
        mime: String = "image/jpeg",
        isAnimated: Boolean = false,
    ) = ScanRow(
        id = id,
        path = "$dir/$name",
        size = size,
        mtime = mtime,
        lastSeen = lastSeen,
        status = status,
        mime = mime,
        isAnimated = isAnimated,
    )

    @Test
    fun `归档的图片文件消失也标记 missing，在原处不变则不动`() {
        val rows = listOf(row("Cache_a", 1, status = "archived"), row("Cache_b", 2, status = "archived"))
        val r = FileClassifier.classify(listOf(file("Cache_b")), rows)
        assertEquals(listOf(1L), r.missingIds)
        assertTrue(r.newFiles.isEmpty() && r.changedFiles.isEmpty() && r.revivedFiles.isEmpty())
    }

    @Test
    fun `库里没有的文件归为新增`() {
        val r = FileClassifier.classify(listOf(file("Cache_a")), emptyList())
        assertEquals(1, r.newFiles.size)
        assertEquals(0, r.changedFiles.size)
    }

    @Test
    fun `size 或 mtime 变化归为 changed`() {
        val rows = listOf(row("Cache_a", 1), row("Cache_b", 2))
        val fs = listOf(
            file("Cache_a", size = 999),
            file("Cache_b", mtime = 2_000_000),
        )
        val r = FileClassifier.classify(fs, rows)
        assertEquals(2, r.changedFiles.size)
        assertTrue(r.newFiles.isEmpty())
    }

    @Test
    fun `应用写回的文件只是时间变新，不算变化`() {
        val rows = listOf(row("Cache_a", 1, status = "missing"), row("Cache_b", 2), row("Cache_c", 3))
        val fs = listOf(
            file("Cache_a", mtime = 1_400_000),
            // 大小变了，或时间在最后看到之后，是 QQ 重新下载的
            file("Cache_b", size = 99, mtime = 1_400_000),
            file("Cache_c", mtime = 1_600_000),
        )
        val r = FileClassifier.classify(fs, rows)
        assertEquals(listOf(1L), r.revivedFiles.map { it.second.id })
        assertEquals(listOf("Cache_b", "Cache_c"), r.changedFiles.map { it.first.name })
    }

    @Test
    fun `完全未变化的文件不产生任何写操作`() {
        val r = FileClassifier.classify(listOf(file("Cache_a")), listOf(row("Cache_a", 1)))
        assertTrue(r.newFiles.isEmpty())
        assertTrue(r.changedFiles.isEmpty())
        assertTrue(r.revivedFiles.isEmpty())
        assertTrue(r.missingIds.isEmpty())
        assertTrue(r.unchangedPairs.isEmpty())
    }

    @Test
    fun `missing 行的文件以相同内容回归时仅恢复 active`() {
        val r = FileClassifier.classify(
            listOf(file("Cache_a")),
            listOf(row("Cache_a", 7, status = "missing")),
        )
        assertEquals(listOf(7L), r.revivedFiles.map { it.second.id })
        assertTrue(r.changedFiles.isEmpty())
    }

    @Test
    fun `active 行的文件消失时标记 missing`() {
        val rows = listOf(row("Cache_a", 1), row("Cache_gone", 2))
        val r = FileClassifier.classify(listOf(file("Cache_a")), rows)
        assertEquals(listOf(2L), r.missingIds)
    }

    @Test
    fun `终态与 missing 行消失时不动`() {
        val rows = listOf(
            row("Cache_d", 1, status = "deleted"),
            row("Cache_q", 2, status = "quarantined"),
            row("Cache_m", 4, status = "missing"),
            row("Cache_p", 5, status = "quarantine_pending"),
        )
        val r = FileClassifier.classify(emptyList(), rows)
        assertTrue(r.missingIds.isEmpty())
    }

    @Test
    fun `QQ 缩略图被 QQ 清掉后标记 missing，不再计入来源统计`() {
        val rows = listOf(
            row("Cache_t", 3, status = "thumbnail_trash"),
            row("Cache_kept", 6, status = "thumbnail_trash"),
        )
        val r = FileClassifier.classify(listOf(file("Cache_kept")), rows)
        assertEquals(listOf(3L), r.missingIds)
    }

    @Test
    fun `文件操作日志进行中时扫描不改写真实路径`() {
        val rows = listOf(
            row("Cache_pending", 1, status = "quarantine_pending"),
            row("Cache_restore", 2, status = "restore_pending"),
        )
        val fs = listOf(
            file("Cache_pending", size = 999),
            file("Cache_restore", size = 888),
        )

        val r = FileClassifier.classify(fs, rows)

        assertTrue(r.newFiles.isEmpty())
        assertTrue(r.changedFiles.isEmpty())
    }

    @Test
    fun `深度校验时收集未变化配对`() {
        val r = FileClassifier.classify(
            listOf(file("Cache_a")),
            listOf(row("Cache_a", 1)),
            collectUnchanged = true,
        )
        assertEquals(1, r.unchangedPairs.size)
        assertEquals(1L, r.unchangedPairs[0].second.id)
    }

    @Test
    fun `翻页竞态产生的重复文件项被去重`() {
        val r = FileClassifier.classify(
            listOf(file("Cache_a"), file("Cache_a")),
            emptyList(),
        )
        assertEquals(1, r.newFiles.size)
    }
}
