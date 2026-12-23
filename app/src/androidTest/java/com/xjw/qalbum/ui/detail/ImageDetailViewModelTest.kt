package com.xjw.qalbum.ui.detail

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xjw.qalbum.TestDatabase
import com.xjw.qalbum.TestSettings
import com.xjw.qalbum.exec
import com.xjw.qalbum.familyPaths
import com.xjw.qalbum.imageRow
import com.xjw.qalbum.md5
import com.xjw.qalbum.service.cleanup.ArchiveManager
import com.xjw.qalbum.service.demo.DemoMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext

/** 看图页：左右滑动的清单，以及操作后停在哪一张 */
@RunWith(AndroidJUnit4::class)
class ImageDetailViewModelTest {
    @get:Rule val database = TestDatabase()
    @get:Rule val testSettings = TestSettings()
    private val db get() = database.db
    private val settings get() = testSettings.repository

    /** 一张图的预览图与原图，原图是代表图 */
    private class Picture(val img: Long, val raw: Long)

    /** 第 n 张在前面第 count - n 位，越后面的越新 */
    private suspend fun seed(count: Int): List<Picture> = (1..count).map { n ->
        val (img, raw) = familyPaths(md5(n))
        Picture(
            db.imageDao().insert(imageRow(img, "chatimg", 100, 1_000L * n)),
            db.imageDao().insert(imageRow(raw, "chatraw", 900, 1_000L * n)),
        )
    }

    private fun viewModel(): ImageDetailViewModel {
        val koin = GlobalContext.get()
        return ImageDetailViewModel(
            db, koin.get(), koin.get(), ArchiveManager(db, settings, testSettings.scope), settings, koin.get(), koin.get(),
            DemoMode(settings, testSettings.scope), testSettings.scope,
        )
    }

    private suspend fun open(id: Long, archiveOnly: Boolean = false): ImageDetailViewModel = viewModel().also { model ->
        withContext(Dispatchers.Main) { model.load(id, archiveOnly) }
        model.await { ids.size > 1 }
    }

    private suspend fun ImageDetailViewModel.await(done: ImageDetailState.Ready.() -> Boolean): ImageDetailState.Ready =
        withTimeout(10_000) { state.first { it is ImageDetailState.Ready && it.done() } as ImageDetailState.Ready }

    @Test
    fun anActionRightAfterSwipingAppliesToThePictureOnScreen() = runBlocking {
        val (first, second, third) = seed(3)
        val model = open(third.raw)
        assertEquals(listOf(third.raw, second.raw, first.raw), model.await { true }.ids)
        withContext(Dispatchers.Main) {
            model.select(second.raw)
            model.toggleArchive()
        }
        // 归档后不在图库显示：到下一张
        val after = model.await { ids.size == 2 }
        assertEquals(listOf(third.raw, first.raw), after.ids)
        assertEquals(first.raw, after.current.id)
        assertEquals(listOf("active", "archived", "active"), listOf(third, second, first).map { db.imageDao().getById(it.raw)!!.status })
    }

    @Test
    fun allVersionsLeaveTheListWhenTheyAreShownSeparately() = runBlocking {
        settings.setGalleryStackVariants(false)
        val (first, second, third) = seed(3)
        val model = open(second.img)
        assertEquals(listOf(third.raw, third.img, second.raw, second.img, first.raw, first.img), model.await { true }.ids)
        withContext(Dispatchers.Main) { model.toggleArchive() }
        val after = model.await { ids.size == 4 }
        assertEquals(listOf(third.raw, third.img, first.raw, first.img), after.ids)
        assertEquals(first.raw, after.current.id)
    }

    @Test
    fun thePageStaysWithTheRemainingVersion() = runBlocking {
        settings.setArchiveVisible(true)
        val (first, second, third) = seed(3)
        val model = open(second.raw)
        assertEquals(2, model.await { true }.variants.size)
        // 代表图不在了，换成同一张图的另一版本
        db.exec("UPDATE images SET status = 'quarantined' WHERE id = ${second.raw}")
        withContext(Dispatchers.Main) { model.toggleArchive() }
        val after = model.await { current.id == second.img }
        assertEquals(listOf(third.raw, second.img, first.raw), after.ids)
        assertTrue(after.current.isArchived)
        // 归档照常显示时只更新标记
        withContext(Dispatchers.Main) { model.toggleArchive() }
        assertEquals(after.ids, model.await { !current.isArchived }.ids)
    }

    @Test
    fun theLastPictureClosesThePage() = runBlocking {
        val (first, second) = seed(2)
        val model = open(first.raw)
        val closed = CompletableDeferred<Unit>()
        withContext(Dispatchers.Main) { model.toggleArchive() }
        // 最后一张没了，退回前一张
        assertEquals(second.raw, model.await { ids.size == 1 }.current.id)
        withTimeout(10_000) { while (!closed.isCompleted) withContext(Dispatchers.Main) { model.toggleArchive { closed.complete(Unit) } } }
    }
}
