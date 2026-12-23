package com.xjw.qalbum.data.paging

import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.xjw.qalbum.data.db.dao.ImageDao
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 批量删除期间网格不逐批刷新：失效后的新一代等闸门打开才加载 */
class RefreshGateTest {
    private class FakeSource : PagingSource<Int, Int>() {
        var loads = 0
        override fun getRefreshKey(state: PagingState<Int, Int>): Int? = null
        override suspend fun load(params: LoadParams<Int>): LoadResult<Int, Int> {
            loads++
            return LoadResult.Page(listOf(1, 2, 3), prevKey = null, nextKey = null)
        }
    }

    private val refresh = PagingSource.LoadParams.Refresh<Int>(key = null, loadSize = 3, placeholdersEnabled = true)

    @Test
    fun `关闸期间首代照常加载，之后的代等到放开`() = runBlocking {
        val gate = RefreshGate()
        val created = mutableListOf<FakeSource>()
        val factory = gate.gated { FakeSource().also { created += it } }
        val first = factory()
        val second = factory()
        val release = CompletableDeferred<Unit>()
        val holding = launch { gate.hold { release.await() } }
        yield()

        assertTrue(first.load(refresh) is PagingSource.LoadResult.Page)
        val pending = async { second.load(refresh) }
        yield()
        assertFalse(pending.isCompleted)
        // 等待期间还没建 Room 分页源，数据库变化不会再触发失效
        assertEquals(1, created.size)

        release.complete(Unit)
        assertTrue(pending.await() is PagingSource.LoadResult.Page)
        assertEquals(listOf(1, 1), created.map { it.loads })
        holding.join()
    }

    @Test
    fun `批量写入期间显示过内容的网格稍后再刷新，没显示过的照常加载，滚动加载不等`() = runBlocking {
        val gate = RefreshGate()
        val factory = gate.gated { FakeSource() }
        val first = factory()
        val release = CompletableDeferred<Unit>()
        val bulk = launch { BulkWrites.hold { release.await() } }
        try {
            yield()
            assertTrue(BulkWrites.active)
            assertTrue(first.load(refresh) is PagingSource.LoadResult.Page)
            val second = factory()
            val pending = async { second.load(refresh) }
            yield()
            assertFalse(pending.isCompleted)
            val append = PagingSource.LoadParams.Append(key = 3, loadSize = 3, placeholdersEnabled = true)
            assertTrue(factory().load(append) is PagingSource.LoadResult.Page)
            release.complete(Unit)
            assertTrue(pending.await() is PagingSource.LoadResult.Page)
        } finally {
            release.complete(Unit)
            bulk.join()
        }
        assertFalse(BulkWrites.active)
    }

    @Test
    fun `按 id 取整行时页码与总数照搬，失效双向传递`() = runBlocking {
        class Ids : PagingSource<Int, ImageDao.IdRow>() {
            override fun getRefreshKey(state: PagingState<Int, ImageDao.IdRow>): Int? = null
            override suspend fun load(params: LoadParams<Int>): LoadResult<Int, ImageDao.IdRow> =
                LoadResult.Page(listOf(3L, 1L, 2L).map(ImageDao::IdRow), prevKey = 4, nextKey = 7, itemsBefore = 4, itemsAfter = 5)
        }
        val ids = Ids()
        val source = IdPagingSource(ids) { page -> page.associateWith { "$it" } }
        assertEquals(PagingSource.LoadResult.Page(listOf("3", "1", "2"), 4, 7, 4, 5), source.load(refresh))
        ids.invalidate()
        assertTrue(source.invalid)

        val other = Ids()
        IdPagingSource(other) { page -> page.associateWith { it } }.invalidate()
        assertTrue(other.invalid)
    }

    @Test
    fun `失效双向传递`() = runBlocking {
        val gate = RefreshGate()
        val created = mutableListOf<FakeSource>()
        val factory = gate.gated { FakeSource().also { created += it } }

        val first = factory()
        first.load(refresh)
        created.last().invalidate()
        assertTrue(first.invalid)

        val second = factory()
        second.load(refresh)
        second.invalidate()
        assertTrue(created.last().invalid)

        // 加载前已失效：建出来的 Room 分页源随即失效
        val third = factory()
        third.invalidate()
        third.load(refresh)
        assertTrue(created.last().invalid)
    }
}
