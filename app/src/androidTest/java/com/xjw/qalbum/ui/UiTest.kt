package com.xjw.qalbum.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.LookaheadScope
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xjw.qalbum.CHATPIC
import com.xjw.qalbum.imageRow
import com.xjw.qalbum.ui.anim.LEAVE_GUARD_MS
import com.xjw.qalbum.ui.anim.OPEN_GUARD_MS
import com.xjw.qalbum.ui.anim.StaggeredEntrance
import com.xjw.qalbum.ui.anim.sharedContainer
import com.xjw.qalbum.ui.anim.transitionTouches
import com.xjw.qalbum.ui.anim.untilScrolled
import com.xjw.qalbum.ui.cleanup.PurgeProgress
import com.xjw.qalbum.ui.cleanup.PurgeProgressDialog
import com.xjw.qalbum.ui.components.PhotoGrid
import com.xjw.qalbum.ui.components.SegmentedGroup
import com.xjw.qalbum.ui.components.ZoomableImage
import com.xjw.qalbum.ui.detail.FollowIds
import com.xjw.qalbum.ui.gallery.GalleryTimelineItem
import com.xjw.qalbum.ui.theme.QAlbumTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 界面行为：看图手势、换窗口时停在当前图、网格删图后不越界、捏合改列数、转场与入场动画、进度对话框 */
@RunWith(AndroidJUnit4::class)
class UiTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun doubleTapPinchAndPageResetShareOneGestureState() {
        val bitmap = Bitmap.createBitmap(800, 450, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint()
        for (column in 0 until 8) {
            paint.color = if (column % 2 == 0) android.graphics.Color.CYAN else android.graphics.Color.RED
            canvas.drawRect(column * 100f, 0f, (column + 1) * 100f, 450f, paint)
        }
        val active = mutableStateOf(true)
        val reset = mutableStateOf(0)
        var zoom = 1f
        var taps = 0
        rule.setContent {
            QAlbumTheme {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    ZoomableImage(bitmap, "preview", Modifier.fillMaxSize(), stateKey = 1,
                        isActive = active.value, resetSignal = reset.value, onTap = { taps++ }, onZoomChanged = { zoom = it })
                }
            }
        }
        val image = rule.onNodeWithContentDescription("preview")
        // 中间偏右的一列是红或青，缩放后仍然可见
        fun previewIsVisible(): Boolean {
            val pixels = image.captureToImage().toPixelMap()
            val pixel = pixels[pixels.width * 9 / 16, pixels.height / 2]
            return (pixel.red > 0.8f && pixel.green < 0.2f && pixel.blue < 0.2f) ||
                (pixel.red < 0.2f && pixel.green > 0.8f && pixel.blue > 0.8f)
        }
        rule.waitUntil(10_000) { previewIsVisible() }
        image.performTouchInput { doubleClick() }
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(2.5f, zoom, 0.05f); assertEquals(0, taps) }
        image.performTouchInput { doubleClick() }
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(1f, zoom, 0.05f) }
        image.performTouchInput { pinch(centerLeft + Offset(40f, 0f), centerRight - Offset(40f, 0f), centerLeft, centerRight) }
        rule.waitForIdle()
        rule.runOnIdle { assertTrue(zoom > 1f) }
        assertTrue("Pinch release must keep the image visible", previewIsVisible())
        rule.runOnIdle { reset.value++ }
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(1f, zoom, 0.05f) }
        image.performTouchInput { doubleClick() }
        rule.waitForIdle()
        rule.runOnIdle { active.value = false }
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(1f, zoom, 0.05f) }
    }

    // ---- 看图页换窗口 ----

    private val ids = mutableStateOf(listOf<Long>())
    private val fallback = mutableStateOf(0)
    /** 各页的创建（+）与释放（-），失败时输出 */
    private val events = mutableListOf<String>()
    private lateinit var pager: PagerState

    private fun showPager(initial: List<Long>, page: Int) {
        ids.value = initial
        rule.setContent {
            val list = ids.value
            val pagerIds = remember { mutableStateOf(list) }
            pager = rememberPagerState(initialPage = page) { pagerIds.value.size }
            FollowIds(pager, pagerIds, list, fallback.value)
            HorizontalPager(state = pager, key = { pagerIds.value[it] }, modifier = Modifier.fillMaxSize()) { index ->
                val id = pagerIds.value[index]
                DisposableEffect(id) {
                    events += "+$id"
                    onDispose { events += "-$id" }
                }
                Box(Modifier.fillMaxSize())
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun openedImageStaysComposedWhenTheWindowFillsInAroundIt() {
        // 先只有这一张，补齐后前面多出 500 张
        showPager(listOf(9_000L), page = 0)
        rule.runOnIdle {
            fallback.value = 500
            ids.value = (8_500L until 9_500L).toList()
        }
        rule.waitForIdle()
        assertEquals(500, pager.currentPage)
        // 这张图没有重建，也没有闪到第一张
        assertFalse(events.toString(), "-9000" in events)
        assertFalse(events.toString(), "+8500" in events)
    }

    @Test
    fun prependedPageKeepsTheImageBeingViewed() {
        showPager((1_000L until 1_200L).toList(), page = 50)
        rule.runOnIdle { ids.value = (500L until 1_200L).toList() }
        rule.waitForIdle()
        assertEquals(550, pager.currentPage)
        assertFalse(events.toString(), "-1050" in events)
    }

    @Test
    fun removedImageFallsBackToTheGivenPage() {
        showPager((1L..5L).toList(), page = 4)
        rule.runOnIdle {
            fallback.value = 3
            ids.value = (1L..4L).toList()
        }
        rule.waitForIdle()
        assertEquals(3, pager.currentPage)
    }

    // ---- 图片网格 ----

    @Test
    fun gridSurvivesItsPagingDataShrinkingRightAfterAScroll() {
        // 400 张图删到 120 张，每两张一个日期标题
        val before: List<GalleryTimelineItem> = (0L until 400L).map(::photo)
        val after: List<GalleryTimelineItem> = (240L until 360L).chunked(2).flatMapIndexed { day, ids ->
            listOf(GalleryTimelineItem.Header(day.toLong(), "第 $day 天")) + ids.map(::photo)
        }
        val data = MutableStateFlow(PagingData.from(before))
        lateinit var grid: LazyGridState
        rule.setContent {
            QAlbumTheme {
                // 共享元素转场会多一遍测量，那时用的还是旧的数量
                LookaheadScope {
                    grid = rememberLazyGridState()
                    PhotoGrid(data.collectAsLazyPagingItems(), columns = 4, selectedIds = emptySet(), onOpen = {}, onSelectedIdsChange = {}, gridState = grid)
                }
            }
        }
        rule.runOnIdle { grid.requestScrollToItem(300) }
        // 刚滑动就收到删图后的数据
        rule.runOnIdle { grid.dispatchRawDelta(40f) }
        rule.runOnIdle { data.value = PagingData.from(after) }
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(after.size, grid.layoutInfo.totalItemsCount) }
    }

    @Test
    fun pinchingChangesTheNumberOfColumnsByOne() {
        val columns = mutableStateOf(4)
        val data = MutableStateFlow(PagingData.from<GalleryTimelineItem>((0L until 200L).map(::photo)))
        rule.setContent {
            QAlbumTheme {
                PhotoGrid(data.collectAsLazyPagingItems(), columns = columns.value, selectedIds = emptySet(), onOpen = {}, onSelectedIdsChange = {},
                    onColumnsChange = { columns.value = it }, modifier = Modifier.testTag("grid"))
            }
        }
        val grid = rule.onNodeWithTag("grid")
        // 一次捏合只改变一列
        grid.performTouchInput { pinch(center - Offset(60f, 0f), centerLeft, center + Offset(60f, 0f), centerRight) }
        rule.runOnIdle { assertEquals(3, columns.value) }
        grid.performTouchInput { pinch(centerLeft, center - Offset(60f, 0f), centerRight, center + Offset(60f, 0f)) }
        rule.runOnIdle { assertEquals(4, columns.value) }
    }

    private fun photo(id: Long) = GalleryTimelineItem.Photo(imageRow("$CHATPIC/chatimg/${id % 1000}/Cache_$id", "chatimg").copy(id = id))

    // ---- 页面转场 ----

    /** 动画收尾很长，不等它结束：返回后离开的页面一淡出就能点到下面的页面；刚打开的页面不接连点的第二下 */
    @Test
    fun tapsDuringAPageTransitionGoToThePageOnScreen() {
        val page = mutableStateOf("a")
        val taps = mutableListOf<String>()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val saved = rememberSaveableStateHolder()
            val transition = updateTransition(page.value, label = "pages")
            transition.AnimatedContent(
                // 与 NavHost 相同，返回时离开的页面盖在上面
                transitionSpec = { ContentTransform(fadeIn(tween(900)), fadeOut(tween(900)), targetContentZIndex = targetState[0].code.toFloat()) },
            ) { shown ->
                saved.SaveableStateProvider(shown) {
                    Box(Modifier.transitionTouches(transition, shown, popped = shown > page.value).fillMaxSize().clickable { taps += shown })
                }
            }
        }

        /** 切到 [target]，过 [ms] 毫秒点一下，返回点到的页面 */
        fun tapAfter(target: String, ms: Long): List<String> {
            rule.mainClock.advanceTimeBy(2_000)
            taps.clear()
            page.value = target
            rule.mainClock.advanceTimeBy(ms)
            rule.onRoot().performTouchInput { click() }
            rule.mainClock.advanceTimeBy(100)
            return taps.toList()
        }
        assertEquals(emptyList<String>(), tapAfter("b", LEAVE_GUARD_MS + 50L))
        assertEquals(listOf("c"), tapAfter("c", OPEN_GUARD_MS + 50L))
        assertEquals(emptyList<String>(), tapAfter("b", LEAVE_GUARD_MS / 2L))
        assertEquals(listOf("a"), tapAfter("a", LEAVE_GUARD_MS + 50L))
    }

    /** 返回的动画还没结束就滑动，顶栏随之收起：入口紧跟着上一行走，不慢半拍 */
    @Test
    fun entryStaysInTheListWhenScrolledWhileReturning() {
        val page = mutableStateOf("detail")
        val topBar = mutableStateOf(120.dp)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            SharedTransitionLayout {
                updateTransition(page.value, label = "pages").AnimatedContent(
                    transitionSpec = { ContentTransform(fadeIn(tween(900)), fadeOut(tween(900))) },
                ) { shown ->
                    if (shown == "detail") {
                        Box(Modifier.sharedContainer("entry", this@SharedTransitionLayout, this).fillMaxSize())
                    } else {
                        val scroll = rememberScrollState()
                        val rowScope = this@SharedTransitionLayout.untilScrolled(scroll, this)
                        Column(Modifier.fillMaxSize().padding(top = topBar.value).testTag("list").verticalScroll(scroll)) {
                            Box(Modifier.testTag("above").fillMaxWidth().height(80.dp))
                            Box(Modifier.sharedContainer("entry", rowScope, this@AnimatedContent).testTag("entry").fillMaxWidth().height(80.dp))
                            Box(Modifier.height(4000.dp))
                        }
                    }
                }
            }
        }
        rule.mainClock.advanceTimeBy(100)
        page.value = "list"
        rule.mainClock.advanceTimeBy(400)
        rule.onNodeWithTag("list").performTouchInput {
            down(center)
            moveBy(Offset(0f, -200f))
        }
        repeat(3) {
            topBar.value -= 30.dp
            rule.mainClock.advanceTimeBy(32)
            val above = rule.onNodeWithTag("above").getUnclippedBoundsInRoot()
            assertEquals(above.bottom.value, rule.onNodeWithTag("entry").getUnclippedBoundsInRoot().top.value, 0.5f)
        }
    }

    /** 入场动画只在第一次显示时播放：返回后立即就位，之后新增的行照常展开 */
    @Test
    fun entrancePlaysOnlyOnTheFirstShow() {
        val page = mutableStateOf("list")
        val rows = mutableStateOf(2)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            QAlbumTheme {
                rememberSaveableStateHolder().SaveableStateProvider(page.value) {
                    if (page.value == "list") StaggeredEntrance(0, Modifier.testTag("list")) {
                        SegmentedGroup {
                            repeat(rows.value) { item(it) { Box(Modifier.fillMaxWidth().height(80.dp).background(Color.Red)) } }
                        }
                    }
                }
            }
        }
        fun height() = rule.onNodeWithTag("list").getUnclippedBoundsInRoot().height.value
        fun color() = rule.onNodeWithTag("list").captureToImage().toPixelMap().let { it[it.width / 2, 10] }
        rule.mainClock.advanceTimeBy(100)
        assertTrue(height() < 160f)
        rule.mainClock.advanceTimeBy(2_000)
        assertEquals(162f, height(), 0.5f)

        page.value = "other"
        rule.mainClock.advanceTimeBy(100)
        page.value = "list"
        rule.mainClock.advanceTimeBy(32)
        assertEquals(162f, height(), 0.5f)
        assertEquals(Color.Red, color())

        rows.value = 3
        rule.mainClock.advanceTimeBy(100)
        assertTrue(height() < 240f)
        rule.mainClock.advanceTimeBy(2_000)
        assertEquals(244f, height(), 0.5f)
    }

    // ---- 进度对话框 ----

    @Test
    fun purgeProgressShowsOnlyAfterHalfASecond() {
        rule.mainClock.autoAdvance = false
        rule.setContent { QAlbumTheme { PurgeProgressDialog(PurgeProgress(300, 1000, "正在移入回收站…")) } }
        rule.mainClock.advanceTimeBy(300)
        assertEquals(0, rule.onAllNodesWithText("正在移入回收站…").fetchSemanticsNodes().size)
        rule.mainClock.advanceTimeBy(400)
        rule.onNodeWithText("正在移入回收站…").assertIsDisplayed()
        rule.onNodeWithText("已处理 300 / 1000 项").assertIsDisplayed()
    }
}
