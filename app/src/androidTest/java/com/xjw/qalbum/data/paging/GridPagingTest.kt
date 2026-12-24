package com.xjw.qalbum.data.paging

import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import androidx.paging.PagingSource
import androidx.paging.PagingSource.LoadParams
import androidx.paging.PagingSource.LoadResult
import androidx.paging.cachedIn
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteProgram
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xjw.qalbum.TestDatabase
import com.xjw.qalbum.data.db.TimelineSql
import com.xjw.qalbum.domain.model.SourceSort
import com.xjw.qalbum.domain.model.sizeBucketId
import com.xjw.qalbum.domain.model.sizeBucketSection
import com.xjw.qalbum.exec
import com.xjw.qalbum.familyPaths
import com.xjw.qalbum.imageRow
import com.xjw.qalbum.longs
import com.xjw.qalbum.md5
import com.xjw.qalbum.ui.gallery.GalleryTimelineItem
import com.xjw.qalbum.ui.gallery.IndexedGrid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/** 网格的有序清单与分页：顺序、分组、翻页位置、快速跳转、定位与刷新 */
@RunWith(AndroidJUnit4::class)
class GridPagingTest {
    @get:Rule val database = TestDatabase()
    private val db get() = database.db
    private val queries = AtomicInteger()

    @Test
    fun indexKeepsOrderAndGroupsEvenPastOneCursorWindow() = runBlocking {
        // 超过默认的游标窗口（约六万行）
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
        // 每组前面有一个标题，标题对应这组的第一张
        assertEquals(100_000 + index.counts.size, index.size)
        val header = index.size - 10_000
        assertEquals(listOf(null, 0L, null), listOf(header - 1, header, header + 1).map(index::headerAt))
        assertEquals(listOf(90_000, 90_001, 90_001).map(index.ids::get), listOf(header - 1, header, header + 1).map(index::idAt))
        assertEquals(index.ids.last(), index.idAt(index.size - 1))
        assertEquals(listOf(1, header - 1, header + 1, index.size - 1), listOf(0, 90_000, 90_001, 99_999).map { index.positionOf(index.ids[it]) })
        assertEquals(-1, index.positionOf(-1L))
    }

    @Test
    fun pagesFollowTheIndexFromAnyPosition() = runBlocking {
        val ids = insert(10)
        // 开头是标题，用这组的第一张代表
        val newest = ids.reversed().let { it.take(1) + it }
        val source = source()
        val first = source.load(LoadParams.Refresh(null, 4, true)) as LoadResult.Page
        assertEquals(newest.take(4), first.data)
        assertEquals(listOf(null, 4, 0, 7), listOf(first.prevKey, first.nextKey, first.itemsBefore, first.itemsAfter))
        val last = source.load(LoadParams.Append(8, 3, true)) as LoadResult.Page
        assertEquals(newest.takeLast(3), last.data)
        assertEquals(listOf(8, null, 0), listOf(last.prevKey, last.nextKey, last.itemsAfter))
        assertEquals(newest.subList(1, 4), (source.load(LoadParams.Prepend(4, 3, true)) as LoadResult.Page).data)
        assertEquals(newest.take(2), (source.load(LoadParams.Prepend(2, 3, true)) as LoadResult.Page).data)
        // 刷新时原来的位置已经超出末尾：停在最后一页
        assertEquals(newest.takeLast(4), (source.load(LoadParams.Refresh(50, 4, true)) as LoadResult.Page).data)
        // 翻多少页都只查一遍清单
        assertEquals(1, queries.get())
    }

    @Test
    fun jumpsReuseTheListAndChangesReloadIt() = runBlocking {
        insert(3_000)
        val grid = Shown(RefreshGate())
        grid.settle { size > 0 }
        // 每天一个标题，张数取自清单
        assertEquals(1, queries.get())
        assertEquals(listOf("（3000）"), grid.headers().map { it.takeLast(6) })
        // 拖到很远的位置：占位换成内容，清单不重查
        grid.jumpTo(2_900)
        grid.settle { getOrNull(2_900) != null }
        assertEquals(1, queries.get())

        db.imageDao().insert(imageRow(familyPaths(md5(9_999))[0], "chatimg"))
        grid.settle { size > 3_001 }
        assertEquals(2, queries.get())
        grid.close()
    }

    @Test
    fun locatingLoadsTheNewListAtThePictureAndReturns() = runBlocking {
        val newest = insert(3_000).reversed()
        val sort = MutableStateFlow(SourceSort.SIZE_DESC)
        val grid = IndexedGrid(db, RefreshGate())
        val scope = CoroutineScope(Dispatchers.Main)
        val pages = sort.flatMapLatest { grid.images(TimelineSql.index(it, stacked = true), it, "images") }.cachedIn(scope)
        val shown = Presenter()
        val watching = scope.launch { pages.collectLatest(shown::collectFrom) }
        withTimeout(10_000) { while (shown.items().size != 3_001) delay(20) }
        watching.cancel()

        // 还按大小排列时不算
        grid.locate(newest[2_000])
        assertNull(grid.located.first())
        sort.value = SourceSort.DATE_DESC
        withContext(Dispatchers.Main) { withTimeout(10_000) { grid.awaitLocated(pages) } }
        // 页面再打开时，不必等待就有这张图和它前后的图片
        val reopened = Presenter()
        val collecting = scope.launch { pages.collectLatest(reopened::collectFrom) }
        withTimeout(10_000) { while (reopened.items().isEmpty()) delay(20) }
        val located = grid.located.first()!!
        assertEquals(2_001, located.position)
        assertTrue(located.isIn(reopened.items()))
        assertEquals(newest.subList(1_950, 2_051), reopened.items().subList(1_951, 2_052).map { (it as GalleryTimelineItem.Photo).image.id })
        assertNull(reopened.items()[1])
        located.finish()
        assertNull(grid.located.first())
        collecting.cancel()

        // 返回原来的排序：那张已经删掉，停在它后面的一张
        val bySize = newest.sortedByDescending { it }
        assertTrue(grid.canReturn.first())
        db.withTransaction { db.exec("UPDATE images SET status = 'quarantined' WHERE id = ${newest[2_000]}") }
        assertEquals(SourceSort.SIZE_DESC, grid.goBack())
        sort.value = SourceSort.SIZE_DESC
        withContext(Dispatchers.Main) { withTimeout(10_000) { grid.awaitLocated(pages) } }
        val back = grid.located.first()!!
        assertEquals(bySize[2_001] to 2_001, back.id to back.position)
        assertFalse(grid.canReturn.first())
        back.finish()

        // 定位后自己换了排序，就不再提示返回
        grid.locate(newest[5])
        assertTrue(grid.canReturn.first())
        sort.value = SourceSort.SIZE_ASC
        withTimeout(10_000) { grid.canReturn.first { !it } }
        scope.cancel()
    }

    @Test
    fun sizeHeadersUseTheWholePictureWhenVersionsAreStacked() = runBlocking {
        val (img, raw, thumb) = familyPaths(md5(1))
        db.imageDao().insertAll(listOf(imageRow(img, "chatimg", 1_100_000), imageRow(raw, "chatraw", 3_355_443), imageRow(thumb, "chatthumb", 53_433)))
        for ((stacked, headers) in listOf(true to listOf("4 MB（1）"), false to listOf("3 MB（1）", "1 MB（1）"))) {
            val grid = Shown(RefreshGate(), SourceSort.SIZE_DESC, stacked)
            grid.settle { size == headers.size * 2 }
            assertEquals(headers, grid.headers())
            grid.close()
        }
    }

    @Test
    fun headersStayUniqueWhilePicturesAreBeingCompressed() = runBlocking {
        // 3 MB 与 2 MB 各 1500 张，按大小排列
        db.imageDao().insertAll((1..3_000).map { imageRow(familyPaths(md5(it))[1], "chatraw", if (it <= 1_500) 3_500_000 else 2_500_000) })
        val gate = RefreshGate()
        val grid = Shown(gate, SourceSort.SIZE_DESC)
        grid.settle { isNotEmpty() }
        gate.hold {
            // 压缩后变小，清单还是旧的：中间这一段大小交错，仍只有原来的两个标题
            db.exec("UPDATE images SET size = 700000, variant_bytes = 700000 WHERE id % 2 = 0")
            grid.jumpTo(1_500)
            grid.settle { getOrNull(1_500) != null }
            assertEquals(listOf("2 MB（1500）"), grid.headers())
        }
        grid.close()
    }

    @Test
    fun theViewerCoversTheWholeListAndFollowsOperations() = runBlocking {
        val newest = insert(3_000).reversed()
        val grid = Shown(RefreshGate())
        grid.settle { size > 0 }
        val opened = grid.items().filterIsInstance<GalleryTimelineItem.Photo>()[2]
        val viewer = grid.preview(opened)!!
        assertEquals(listOf(2, 3_000), listOf(viewer.start, viewer.ids.size))
        // 网格没加载到的位置，翻到附近才读取
        assertNull(viewer[2_900])
        viewer.loadAround(2_890)
        assertEquals(newest[2_900], viewer[2_900]!!.image.id)

        // 一张移走，一张换成别的版本
        viewer.update(mapOf(newest[2] to null, newest[4] to GalleryTimelineItem.Photo(opened.image.copy(id = 99_999))))
        assertEquals(listOf(newest[0], newest[1], newest[3], 99_999L, newest[5]), viewer.ids.take(5))
        assertEquals(2_999, viewer.ids.size)
        // 重新读取：没有了的去掉，还在的更新内容
        db.exec("DELETE FROM images WHERE id = ${newest[0]}")
        db.exec("UPDATE images SET size = 7 WHERE id = ${newest[1]}")
        viewer.reload(listOf(newest[0], newest[1]))
        assertEquals(listOf(newest[1], newest[3]), viewer.ids.take(2))
        assertEquals(7L, viewer[0]!!.image.size)
        grid.close()
    }

    @Test
    fun theGridKeepsStillDuringAnOperationAndReloadsOnce() = runBlocking {
        val ids = insert(20)
        val gate = RefreshGate()
        val grid = Shown(gate)
        grid.settle { size == 21 }
        gate.hold {
            for (id in ids.take(5)) {
                db.imageDao().markMissingByIds(listOf(id), scanStart = Long.MAX_VALUE)
                delay(60)
            }
            delay(300)
            assertEquals(21, grid.items().size)
        }
        grid.settle { size == 16 }
        assertEquals(2, queries.get())
        grid.close()
    }

    /** 收集一个网格，与页面里的用法相同 */
    private inner class Shown(gate: RefreshGate, sort: SourceSort = SourceSort.DATE_DESC, stacked: Boolean = true) {
        private val scope = CoroutineScope(Dispatchers.Main)
        private val grid = IndexedGrid(db, gate)
        private val presenter = Presenter()

        init {
            val query = TimelineSql.index(sort, stacked)
            // 每执行一次绑定一次参数
            val counted = object : SupportSQLiteQuery by query {
                override fun bindTo(statement: SupportSQLiteProgram) {
                    queries.incrementAndGet()
                    query.bindTo(statement)
                }
            }
            val pages = grid.images(counted, sort, "images").cachedIn(scope)
            scope.launch { pages.collectLatest(presenter::collectFrom) }
        }

        suspend fun items(): List<GalleryTimelineItem?> = presenter.items()
        suspend fun headers() = items().filterIsInstance<GalleryTimelineItem.Header>().map { it.label }
        fun preview(photo: GalleryTimelineItem.Photo) = grid.preview(photo)
        suspend fun jumpTo(index: Int) = withContext(Dispatchers.Main) { presenter[index] }
        suspend fun settle(done: List<GalleryTimelineItem?>.() -> Boolean) = withTimeout(10_000) { while (!items().done()) delay(20) }
        fun close() = scope.cancel()
    }

    private class Presenter : PagingDataPresenter<GalleryTimelineItem>() {
        override suspend fun presentPagingDataEvent(event: PagingDataEvent<GalleryTimelineItem>) = Unit
        suspend fun items(): List<GalleryTimelineItem?> = withContext(Dispatchers.Main) { snapshot() }
    }

    private suspend fun insert(count: Int): List<Long> {
        db.imageDao().insertAll((1..count).map { imageRow(familyPaths(md5(it))[0], "chatimg", mtime = 1_000L * it) })
        return db.longs("SELECT id FROM images ORDER BY id")
    }

    private fun source(): PagingSource<Int, Long> = GridPagingSource(
        index = {
            queries.incrementAndGet()
            db.gridIndex(gridQuery("images i", emptyList(), SourceSort.DATE_DESC, id = "i.id", time = "i.mtime", bytes = "i.size"), ::sizeGroup)
        },
        page = { index, positions -> positions.map(index::idAt) },
    )

    private fun sizeGroup(value: Long) = sizeBucketId(value).let { it to sizeBucketSection(it) }
}
