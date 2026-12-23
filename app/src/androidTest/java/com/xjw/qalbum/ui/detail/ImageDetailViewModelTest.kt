package com.xjw.qalbum.ui.detail

import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xjw.qalbum.TestDatabase
import com.xjw.qalbum.TestSettings
import com.xjw.qalbum.appContext
import com.xjw.qalbum.exec
import com.xjw.qalbum.familyPaths
import com.xjw.qalbum.imageRow
import com.xjw.qalbum.md5
import com.xjw.qalbum.qq.QqSourceRepository
import com.xjw.qalbum.service.cleanup.ArchiveManager
import com.xjw.qalbum.service.cleanup.rules.CleanupRule
import com.xjw.qalbum.service.demo.DemoMode
import com.xjw.qalbum.ui.cleanup.RulePreviewViewModel
import com.xjw.qalbum.ui.gallery.GalleryTimelineItem
import com.xjw.qalbum.ui.sources.QqSourceBrowseViewModel
import com.xjw.qalbum.ui.sources.SourceBrowseTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
        // 归档照常显示时只更新标记。上一次操作可能还在收尾，没被接受就再点一次
        val unarchived = withTimeout(10_000) {
            generateSequence { }.firstNotNullOf {
                withContext(Dispatchers.Main) { model.toggleArchive() }
                withTimeoutOrNull(500) { model.await { !current.isArchived } }
            }
        }
        assertEquals(after.ids, unarchived.ids)
    }

    @Test
    fun theArchivePageAlsoStaysWithTheRemainingVersion() = runBlocking {
        val (first, second, third) = seed(3)
        db.imageDao().archive(listOf(first.raw, second.raw, third.raw), hidden = true)
        val model = open(second.raw, archiveOnly = true)
        assertEquals(listOf(third.raw, second.raw, first.raw), model.await { true }.ids)
        db.exec("UPDATE images SET status = 'quarantined' WHERE id = ${second.raw}")
        // 没有文件访问，保存不成，只更新清单
        withContext(Dispatchers.Main) { model.saveCurrent(null, alsoTrash = false) }
        assertEquals(listOf(third.raw, second.img, first.raw), model.await { current.id == second.img }.ids)
    }

    @Test
    fun ruleAndChatViewersFollowAllVersionsOfThePicture() = runBlocking {
        val (first, second) = seed(2)
        val koin = GlobalContext.get()
        val archive = ArchiveManager(db, settings, testSettings.scope)
        val demo = DemoMode(settings, testSettings.scope)
        val rule = RulePreviewViewModel(
            CleanupRule.OldPictures.id, db, koin.get(), koin.get(), koin.get(), archive, koin.get(), settings, testSettings.scope, koin.get(), demo,
        )
        fun ids(changes: Map<Long, GalleryTimelineItem.Photo?>) = changes.mapValues { it.value?.image?.id }
        // 确认框里的大小按全部版本合计
        assertEquals(2_000L, rule.bytesOf(listOf(first.raw, second.raw)))
        // 归档连同其他版本，都不再列出
        archive.archive(listOf(first.raw), from = "test")
        assertEquals(mapOf(first.raw to null, first.img to null), ids(rule.changes(listOf(first.raw))))
        assertEquals(mapOf(second.raw to second.raw, second.img to second.img), ids(rule.changes(listOf(second.raw))))

        val sources = QqSourceRepository(appContext, db, settings, koin.get(), koin.get(), testSettings.scope, koin.get(), archive)
        val chat = QqSourceBrowseViewModel(
            SourceBrowseTarget.All, sources, settings, koin.get(), koin.get(), archive, testSettings.scope, koin.get(), demo,
        )
        // 合并显示：代表版本移走后换成剩下的那个，都没有了才去掉
        db.exec("UPDATE images SET status = 'quarantined' WHERE id = ${second.raw}")
        assertEquals(mapOf(second.raw to second.img, second.img to second.img), ids(chat.changes(listOf(second.raw))))
        db.exec("UPDATE images SET status = 'quarantined' WHERE id = ${second.img}")
        assertEquals(mapOf(second.raw to null, second.img to null), ids(chat.changes(listOf(second.img))))
        listOf(rule, chat).forEach { it.viewModelScope.cancel() }
    }

    @Test
    fun theLastPictureClosesThePage() = runBlocking {
        val (first, second) = seed(2)
        val model = open(first.raw)
        withContext(Dispatchers.Main) { model.toggleArchive() }
        // 最后一张没了，退回前一张
        assertEquals(second.raw, model.await { ids.size == 1 }.current.id)
        // 只有一张的，归档后就没有图了
        val only = viewModel()
        withContext(Dispatchers.Main) { only.load(second.raw) }
        only.await { true }
        val closed = CompletableDeferred<Unit>()
        withContext(Dispatchers.Main) { only.toggleArchive { closed.complete(Unit) } }
        withTimeout(10_000) { closed.await() }
    }
}
