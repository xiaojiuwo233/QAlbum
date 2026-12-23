package com.xjw.qalbum.ui.gallery

import androidx.compose.ui.geometry.Offset
import com.xjw.qalbum.domain.model.dayKey
import com.xjw.qalbum.domain.model.dayGroup
import com.xjw.qalbum.domain.model.sizeBucketId
import com.xjw.qalbum.domain.model.sizeBucketSection
import com.xjw.qalbum.ui.components.GridHeights
import com.xjw.qalbum.ui.components.ScrollDirectory
import com.xjw.qalbum.ui.components.SteadyFinger
import com.xjw.qalbum.ui.components.dragSpeed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** 分组的范围、网格的目录与位置换算、拖动把手时的抖动 */
class TimelineSectionsTest {

    @Test
    fun `大小分组的区间与分组键一一对应`() {
        val random = Random(19)
        val sizes = listOf(0L, 1, 10_239, 10_240, 99_999, 102_399, 102_400, 1_023_999, 1_024_000, 1_048_575, 1_048_576,
            3_500_000, 4_400_000, 10_485_759, 10_485_760, 500_000_000) + List(5_000) { random.nextLong(0, 30_000_000) }
        for (size in sizes) {
            val bucket = sizeBucketId(size)
            val section = sizeBucketSection(bucket)
            assertTrue("$size", size >= section.low && size < section.high)
            assertEquals("$size", bucket, sizeBucketId(section.low))
            if (section.high != Long.MAX_VALUE) assertEquals("$size", bucket, sizeBucketId(section.high - 1))
        }
    }

    @Test
    fun `一天的范围覆盖当天任意时刻`() {
        val random = Random(7)
        repeat(2_000) {
            val time = random.nextLong(1_500_000_000_000, 1_800_000_000_000)
            val day = dayGroup(time).second
            assertTrue(time >= day.from && time < day.until)
            assertEquals(dayKey(time), dayKey(day.from))
            assertEquals(dayKey(time), dayKey(day.until - 1))
            assertNotEquals(dayKey(time), dayKey(day.until))
        }
    }

    @Test
    fun `目录里每组图片前面有一个标题`() {
        val directory = ScrollDirectory(listOf(entry(2, "A"), entry(1, "B"), entry(3, "C")))
        assertEquals(9, directory.size)
        assertEquals(listOf("A", null, null, "B", null, "C", null, null, null), (0 until 9).map { directory.headerAt(it)?.label })
        assertEquals(listOf(0, 3, 5), (0 until 9).filter(directory::isHeader))
        // 刷新时可能问到范围以外
        assertNull(directory.headerAt(9))
        assertFalse(directory.isHeader(9))
        assertEquals(0, ScrollDirectory(emptyList()).size)
    }

    @Test
    fun `网格位置与高度互相换算`() {
        // 每行 4 张，行高 100，标题高 50：A 占 50 + 200，B 占 50 + 100
        val heights = GridHeights(ScrollDirectory(listOf(entry(6, "A"), entry(1, "B"))), columns = 4, row = 100, header = 50)
        assertEquals(400L, heights.total)
        assertEquals(listOf(0L, 50L, 50L, 50L, 50L, 150L, 150L, 250L, 300L), (0..8).map(heights::topOf))
        assertEquals(listOf(0 to 0, 0 to 49, 1 to 0, 1 to 99, 5 to 0, 7 to 20, 8 to 10), listOf(0L, 49L, 50L, 149L, 150L, 270L, 310L).map(heights::itemAt))
        assertEquals(listOf("A", "A", "B", "B"), listOf(0L, 249L, 250L, 399L).map { heights.entryAt(it)?.label })
    }

    @Test
    fun `同一天有很多张时位置仍然连续变化`() {
        val heights = GridHeights(ScrollDirectory(listOf(entry(6_000, "昨天"))), columns = 4, row = 326, header = 162)
        val rows = (0L until heights.total step 5_000).map { y ->
            val (item, offset) = heights.itemAt(y)
            assertEquals(y, heights.topOf(item) + offset)
            item
        }
        assertEquals(rows.size, rows.distinct().size)
        assertEquals(rows.sorted(), rows)
    }

    @Test
    fun `手指停住时的抖动与横着移开时的偏移不算移动`() {
        val finger = SteadyFinger(Offset(300f, 100f), slop = 12f, restSlop = 4f)
        fun moves(vararg to: Triple<Float, Float, Long>) = to.map { (x, y, time) -> finger.moveTo(Offset(x, y), time) }
        // 刚按下：12 以内不动，超过后只走超出的部分
        assertEquals(listOf(null, null, 1f, 20f), moves(Triple(300f, 108f, 10), Triple(300f, 90f, 20), Triple(300f, 113f, 30), Triple(300f, 133f, 40)))
        // 停住一会儿后抖动
        assertEquals(listOf(2f, null, null), moves(Triple(300f, 135f, 60), Triple(300f, 134f, 400), Triple(300f, 138f, 600)))
        // 从停住的地方接着走，方向相反也一样
        assertEquals(listOf(1f, 20f, null, -1f), moves(Triple(300f, 140f, 610), Triple(300f, 160f, 620), Triple(300f, 159f, 1_000), Triple(300f, 155f, 1_010)))
        // 停住前最后一步很小，抬手时的偏移也不算
        assertEquals(listOf(2f, null), moves(Triple(300f, 157f, 1_020), Triple(300f, 159f, 2_000)))
        // 停住后横着移开
        assertEquals(listOf(null, null, null), moves(Triple(280f, 162f, 2_010), Triple(260f, 168f, 2_020), Triple(260f, 170f, 2_030)))
        // 移动途中横着移开，再上下移动
        assertEquals(listOf(6f, 0f, 0f, 10f), moves(Triple(260f, 178f, 2_040), Triple(240f, 182f, 2_050), Triple(220f, 185f, 2_060), Triple(218f, 195f, 2_070)))
    }

    @Test
    fun `手指往左移开后逐渐放慢，最慢时与滑动网格一样`() {
        assertEquals(listOf(10_000.0, 10_000.0), listOf(15f, 80f).map { dragSpeed(10_000.0, it) })
        assertEquals(1_000.0, dragSpeed(10_000.0, 200f), 0.01)
        assertEquals(listOf(1.0, 1.0), listOf(320f, 400f).map { dragSpeed(10_000.0, it) })
        val speeds = (80..320 step 20).map { dragSpeed(10_000.0, it.toFloat()) }
        assertEquals(speeds.sortedDescending(), speeds)
        // 图片少时本来就不快，同样的距离放慢得少
        assertEquals(10.0, dragSpeed(20.0, 200f), 0.6)
    }

    private fun entry(count: Int, label: String) = ScrollDirectory.Entry(count, label, null)

    @Test
    fun `日期目录跨年时按年份标刻度，只有一年时按月份`() {
        // date_bucket = 年 × 1000 + 当年第几天
        val severalYears = dateDirectory(linkedMapOf(2_026_280L to 10, 2_026_100L to 5, 2_025_300L to 20))
        assertEquals(listOf("2026年10月7日", "2026年4月10日", "2025年10月27日"), severalYears.entries.map { it.label })
        assertEquals(listOf("2026", null, "2025"), severalYears.entries.map { it.mark })
        val oneYear = dateDirectory(linkedMapOf(2_026_100L to 5, 2_026_279L to 3, 2_026_280L to 10))
        assertEquals(listOf("4月", "10月", null), oneYear.entries.map { it.mark })
    }

    @Test
    fun `大小目录以 MB 档和「1 MB 以下」为刻度`() {
        val directory = sizeDirectory(linkedMapOf(100_000L to 2, 10_004L to 3, 10_001L to 4, 1_005L to 5, 1_002L to 6, 0L to 1))
        assertEquals(listOf("10 MB 以上", "4 MB", "1 MB", "500 KB", "200 KB", "10 KB 以下"), directory.entries.map { it.label })
        assertEquals(listOf("10 MB 以上", "4 MB", "1 MB", "1 MB 以下", null, null), directory.entries.map { it.mark })
        // 来源页「最小优先」
        val ascending = sizeDirectory(linkedMapOf(0L to 1, 1_002L to 6, 10_004L to 3))
        assertEquals(listOf("10 KB 以下", "200 KB", "4 MB"), ascending.entries.map { it.label })
        assertEquals(listOf("1 MB 以下", null, "4 MB"), ascending.entries.map { it.mark })
    }
}
