package com.xjw.qalbum.data.paging

import androidx.paging.PagingSource
import androidx.paging.PagingSource.LoadParams
import androidx.paging.PagingSource.LoadResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xjw.qalbum.TestDatabase
import com.xjw.qalbum.domain.model.SourceSort
import com.xjw.qalbum.domain.model.sizeBucketId
import com.xjw.qalbum.domain.model.sizeBucketSection
import com.xjw.qalbum.exec
import com.xjw.qalbum.familyPaths
import com.xjw.qalbum.imageRow
import com.xjw.qalbum.md5
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 网格的有序清单与按它分页：顺序、分组、各种翻页位置、数据变化后失效 */
@RunWith(AndroidJUnit4::class)
class GridPagingTest {
    @get:Rule val database = TestDatabase()
    private val db get() = database.db
    private var queries = 0

    @Test
    fun indexKeepsOrderAndGroupsEvenPastOneCursorWindow() = runBlocking {
        // 超过一个默认游标窗口（约六万行）；大小从大到小，每千张一档
        db.exec("CREATE TABLE many(id INTEGER PRIMARY KEY, time INTEGER, bytes INTEGER)")
        db.exec("WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 100000) INSERT INTO many SELECT i, i, (i / 1000) * 1024 FROM n")
        val query = gridQuery("many", emptyList(), SourceSort.SIZE_DESC, id = "id", time = "time", bytes = "bytes")
        val index = db.gridIndex(query, ::sizeGroup)
        assertEquals(100_000, index.ids.size)
        assertEquals(100_000L, index.ids.first())
        assertEquals((99_999L downTo 99_000L).toList(), index.ids.slice(1..1000))
        assertEquals(100_000, index.counts.values.sum())
        // 不到 10 KB 的一组：第 1～9999 张，在清单最后
        assertEquals(9_999, index.counts.getValue(0L))
        assertEquals(index.ids.takeLast(9_999), index.idsIn(0L))
        assertEquals(emptyList<Long>(), index.idsIn(-1L))
    }

    @Test
    fun pagesFollowTheIndexFromAnyPosition() = runBlocking {
        val ids = insert(10)
        val newest = ids.reversed()
        val source = source()
        val first = source.load(LoadParams.Refresh(null, 4, true)) as LoadResult.Page
        assertEquals(newest.take(4), first.data)
        assertEquals(listOf(null, 4, 0, 6), listOf(first.prevKey, first.nextKey, first.itemsBefore, first.itemsAfter))
        val last = source.load(LoadParams.Append(8, 3, true)) as LoadResult.Page
        assertEquals(newest.takeLast(2), last.data)
        assertEquals(listOf(8, null, 0), listOf(last.prevKey, last.nextKey, last.itemsAfter))
        assertEquals(newest.subList(1, 4), (source.load(LoadParams.Prepend(4, 3, true)) as LoadResult.Page).data)
        assertEquals(newest.take(2), (source.load(LoadParams.Prepend(2, 3, true)) as LoadResult.Page).data)
        // 刷新时原来的位置已经超出末尾：停在最后一页
        assertEquals(newest.takeLast(4), (source.load(LoadParams.Refresh(50, 4, true)) as LoadResult.Page).data)
        // 翻多少页都只查一遍清单
        assertEquals(1, queries)
    }

    @Test
    fun changesInvalidateTheSource() = runBlocking {
        insert(3)
        val source = source()
        source.load(LoadParams.Refresh(null, 4, true))
        assertTrue(!source.invalid)
        db.imageDao().insert(imageRow(familyPaths(md5(99))[0], "chatimg"))
        withTimeout(5_000) { while (!source.invalid) delay(20) }
        assertTrue(source.load(LoadParams.Append(0, 4, true)) is LoadResult.Invalid)
    }

    @Test
    fun changesWhileListingAreShownFirstAndRefreshedAfter() = runBlocking {
        insert(3)
        val source = source(whileListing = {
            db.imageDao().insert(imageRow(familyPaths(md5(99))[0], "chatimg"))
            delay(500)
        })
        assertEquals(3, (source.load(LoadParams.Refresh(null, 4, true)) as LoadResult.Page).data.size)
        withTimeout(5_000) { while (!source.invalid) delay(20) }
    }

    private suspend fun insert(count: Int): List<Long> =
        (1..count).map { db.imageDao().insert(imageRow(familyPaths(md5(it))[0], "chatimg", mtime = 1_000L * it)) }

    private fun source(whileListing: suspend () -> Unit = {}): PagingSource<Int, Long> = GridPagingSource(
        db, arrayOf("images"),
        index = {
            queries++
            db.gridIndex(gridQuery("images i", emptyList(), SourceSort.DATE_DESC, id = "i.id", time = "i.mtime", bytes = "i.size"), ::sizeGroup)
                .also { whileListing() }
        },
        rows = { ids -> db.imageDao().getAnyByIds(ids).associate { it.id to it.id } },
    )

    private fun sizeGroup(value: Long) = sizeBucketId(value).let { it to sizeBucketSection(it) }
}
