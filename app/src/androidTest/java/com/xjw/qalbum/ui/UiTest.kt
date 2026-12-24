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
import androidx.compose.foundation.lazy.grid.GridItemSpan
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
import androidx.compose.ui.test.TouchInjectionScope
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
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.paging.LoadState
import androidx.paging.LoadStates
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xjw.qalbum.CHATPIC
import com.xjw.qalbum.imageRow
import com.xjw.qalbum.ui.anim.LEAVE_GUARD_MS
import com.xjw.qalbum.ui.anim.OPEN_GUARD_MS
import com.xjw.qalbum.ui.anim.StaggeredEntrance
import com.xjw.qalbum.ui.anim.TransitionPage
import com.xjw.qalbum.ui.anim.sharedContainer
import com.xjw.qalbum.ui.anim.untilScrolled
import com.xjw.qalbum.ui.cleanup.PurgeProgress
import com.xjw.qalbum.ui.cleanup.PurgeProgressDialog
import com.xjw.qalbum.ui.components.PhotoGrid
import com.xjw.qalbum.ui.components.ReturnToTop
import com.xjw.qalbum.ui.components.ScrollDirectory
import com.xjw.qalbum.ui.components.SegmentedGroup
import com.xjw.qalbum.ui.components.ZoomableImage
import com.xjw.qalbum.ui.detail.FollowIds
import com.xjw.qalbum.ui.gallery.GalleryTimelineItem
import com.xjw.qalbum.ui.gallery.Located
import com.xjw.qalbum.ui.theme.QAlbumTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 界面行为：看图手势、换窗口时停在当前图、网格删图与刷新、按时间定位、捏合改列数、快速滚动条、转场与入场动画、进度对话框 */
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

    private val header = listOf(GalleryTimelineItem.Header(1, "今天"))
    private val bySize = PagingData.from(header + (0L until 400L).map(::photo))
    private val byDate = PagingData.from(header + (399L downTo 0L).map(::photo))
    private val pages = MutableStateFlow(bySize)
    private val order = mutableStateOf("size")
    private val loading = mutableStateOf(false)
    private val located = mutableStateOf<Located?>(null)
    private var arrived = 0

    private fun showLocating() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            QAlbumTheme {
                grid = rememberLazyGridState()
                ReturnToTop(grid, order.value, locating = { located.value != null })
                if (!loading.value) PhotoGrid(
                    pages.collectAsLazyPagingItems(), columns = 4, selectedIds = emptySet(), onOpen = {}, onSelectedIdsChange = {}, gridState = grid,
                    located = located.value, onLocated = { arrived++ }, modifier = Modifier.testTag("grid"),
                )
            }
        }
        rule.mainClock.advanceTimeBy(100)
    }

    private fun assertInTheMiddle(name: String) {
        val screen = rule.onNodeWithTag("grid").getUnclippedBoundsInRoot()
        val tile = rule.onNodeWithContentDescription(name).getUnclippedBoundsInRoot()
        assertTrue("$tile $screen", tile.top > screen.height / 4 && tile.bottom < screen.height * 3 / 4)
    }

    /** 从按大小排列换成按时间排列：新的清单到了才滚动，图片在屏幕中间，换排序不回到顶部；几秒后结束 */
    @Test
    fun locatingShowsThePictureInTheNewOrder() {
        showLocating()
        located.value = Located(149, 251) { located.value = null }
        rule.mainClock.advanceTimeBy(100)
        assertEquals(0 to 0, arrived to grid.firstVisibleItemIndex)

        pages.value = byDate
        rule.mainClock.advanceTimeBy(100)
        order.value = "date"
        rule.mainClock.advanceTimeBy(100)
        assertEquals(1, arrived)
        assertInTheMiddle("Cache_149")

        rule.mainClock.advanceTimeBy(3_000)
        assertEquals(null, located.value)
        assertTrue(grid.firstVisibleItemIndex > 200)
        order.value = "size"
        rule.mainClock.advanceTimeBy(100)
        assertEquals(1 to 0, arrived to grid.firstVisibleItemIndex)
    }

    /** 刷新时新目录先到、图片还是旧的：排法不变，屏幕外不多建格子，否则会卡顿，还会去很远的地方加载 */
    @Test
    fun aRefreshInTheMiddleOnlyBuildsWhatIsOnScreen() {
        // 300 天每天两张，只加载了中间一段
        fun days(first: Int) = ScrollDirectory(List(300) { ScrollDirectory.Entry(if (it == 0) first else 2, "第 $it 天", null) })
        val loaded = (100 until 200).flatMap { day -> listOf(GalleryTimelineItem.Header(day.toLong(), "第 $day 天"), photo(day * 2L), photo(day * 2L + 1)) }
        val idle = LoadState.NotLoading(false)
        fun page(before: Int) = PagingData.from(loaded, LoadStates(idle, idle, idle), placeholdersBefore = before, placeholdersAfter = 300)
        val rows = MutableStateFlow(page(300))
        val days = mutableStateOf(days(first = 2))
        val built = mutableSetOf<Long>()
        rule.setContent {
            QAlbumTheme {
                LookaheadScope {
                    grid = rememberLazyGridState(initialFirstVisibleItemIndex = 450)
                    PhotoGrid(rows.collectAsLazyPagingItems(), columns = 4, selectedIds = emptySet(), onOpen = {}, onSelectedIdsChange = {}, gridState = grid,
                        directory = days.value, tileModel = { built += it.image.id; it.image.id }, modifier = Modifier.testTag("grid"))
                }
            }
        }
        touch { swipe(center, center - Offset(0f, 300f), 400) }
        // 最前面一天少了一张
        built.clear()
        days.value = days(first = 1)
        rule.waitForIdle()
        rows.value = page(299)
        rule.waitForIdle()
        val visible = grid.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? Long }
        assertTrue("${visible.size}", visible.size > 10)
        assertTrue("多建了 ${built - visible.toSet()}", (built - visible.toSet()).size <= 8)
    }

    /** 没等准备好就返回：网格还在加载时已经换了排序，出现后仍停在那张图上 */
    @Test
    fun locatingWinsWhenTheGridAppearsLater() {
        loading.value = true
        showLocating()
        order.value = "date"
        rule.mainClock.advanceTimeBy(100)
        located.value = Located(149, 251) { located.value = null }
        pages.value = byDate
        loading.value = false
        rule.mainClock.advanceTimeBy(300)
        assertInTheMiddle("Cache_149")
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

    // ---- 快速滚动条 ----

    private val selected = mutableStateOf(emptySet<Long>())
    private val opened = mutableListOf<Long>()
    private lateinit var grid: LazyGridState
    private val directory = mutableStateOf(oneDay(4_000))
    private fun oneDay(count: Int) = ScrollDirectory(listOf(ScrollDirectory.Entry(count, "今天", null)))

    /** 同一天的 4000 张图，上面有一块 160dp 高的内容；滚动一小段让把手出现 */
    private fun showOneDay() {
        val data = MutableStateFlow(PagingData.from(listOf(GalleryTimelineItem.Header(1, "今天")) + (0L until 4_000L).map(::photo)))
        rule.setContent {
            QAlbumTheme {
                grid = rememberLazyGridState()
                PhotoGrid(
                    data.collectAsLazyPagingItems(), columns = 4, selectedIds = selected.value, onOpen = { opened += it.image.id },
                    onSelectedIdsChange = { selected.value = it }, gridState = grid, directory = directory.value, fastScroll = true, modifier = Modifier.testTag("grid"),
                    leadingContent = { item(span = { GridItemSpan(maxLineSpan) }) { Box(Modifier.height(160.dp)) } },
                )
            }
        }
        touch { swipe(center, center - Offset(0f, 300f), 400) }
        rule.mainClock.advanceTimeBy(500)
    }

    private fun touch(block: TouchInjectionScope.() -> Unit) {
        rule.onNodeWithTag("grid").performTouchInput(block)
        rule.waitForIdle()
    }

    /** 按在把手中间，过 [holdMs] 毫秒 */
    private fun pressThumb(holdMs: Long) {
        val thumb = rule.onNodeWithContentDescription("快速滚动").getUnclippedBoundsInRoot()
        touch { down(Offset(width - 15.dp.toPx(), ((thumb.top + thumb.bottom) / 2).toPx())) }
        rule.mainClock.advanceTimeBy(holdMs)
    }

    private fun position() = grid.firstVisibleItemIndex to grid.firstVisibleItemScrollOffset

    @Test
    fun draggingTheThumbMovesEvenlyInsideOneBigDay() {
        showOneDay()
        pressThumb(100)
        val rows = (1..4).map {
            touch { moveBy(Offset(0f, 60.dp.toPx()), 100) }
            grid.firstVisibleItemIndex / 4
        }
        // 每次移动同样的距离，滚过的行数也相同
        val steps = rows.zipWithNext { from, to -> to - from }
        assertTrue("$rows", steps.all { it > 50 } && steps.max() - steps.min() <= 1)
        // 松手后停在原处，拖回顶部时露出最上面的内容
        val before = position()
        touch { up() }
        assertEquals(before, position())
        pressThumb(100)
        touch { moveBy(Offset(0f, -2_000.dp.toPx()), 100) }
        assertEquals(0 to 0, position())
        touch { up() }
    }

    @Test
    fun swipesAndTapsOnTheThumbAreNotDrags() {
        showOneDay()
        // 一落下就划开的是在滑动网格，跟着手指只滚过一两行
        assertEquals(0, grid.firstVisibleItemIndex)
        pressThumb(0)
        touch { repeat(5) { moveBy(Offset(0f, -40.dp.toPx()), 8) } }
        assertTrue("${position()}", grid.firstVisibleItemIndex in 1..12)
        touch { cancel() }
        // 点按与长按都不会碰到把手下面的图片
        pressThumb(40)
        touch { up() }
        pressThumb(1_000)
        touch { up() }
        assertEquals(emptyList<Long>(), opened)
        assertEquals(emptySet<Long>(), selected.value)
    }

    @Test
    fun movingTheFingerAwayFromTheThumbSlowsItDown() {
        showOneDay()
        pressThumb(100)
        touch { moveBy(Offset(0f, 60.dp.toPx()), 100) }
        val start = grid.firstVisibleItemIndex
        touch { moveBy(Offset(0f, 60.dp.toPx()), 100) }
        val full = grid.firstVisibleItemIndex - start
        // 横着移开时位置不变，之后同样的移动只走一小段
        val away = position()
        touch { repeat(10) { moveBy(Offset(-24.dp.toPx(), 2.dp.toPx()), 16) } }
        assertEquals(away, position())
        rule.onNodeWithText("今天 · 慢速").assertIsDisplayed()
        touch { moveBy(Offset(0f, 60.dp.toPx()), 100) }
        val slow = grid.firstVisibleItemIndex - away.first
        assertTrue("$full $slow", slow in 1..full / 10)
        touch { up() }
    }

    /** 刷新时目录先到：图片还是旧的，目录已经多了几百张 */
    @Test
    fun aRefreshDuringTheDragDoesNotBreakIt() {
        showOneDay()
        pressThumb(100)
        touch { moveBy(Offset(0f, 60.dp.toPx()), 100) }
        directory.value = oneDay(4_500)
        rule.waitForIdle()
        touch { moveBy(Offset(0f, -100.dp.toPx()), 100) }
        assertEquals(0 to 0, position())
        touch { moveBy(Offset(0f, 2_000.dp.toPx()), 100) }
        assertFalse(grid.canScrollForward)
        touch { up() }
    }

    @Test
    fun aRestingFingerDoesNotDriftOnRelease() {
        showOneDay()
        pressThumb(100)
        touch { moveBy(Offset(0f, 100.dp.toPx()), 100) }
        val rested = position()
        touch { moveBy(Offset(0f, 1f), 400) }
        touch { moveBy(Offset(0f, 1f), 10) }
        touch { up() }
        assertEquals(rested, position())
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
                    TransitionPage(shown, popped = shown > page.value) { Box(Modifier.fillMaxSize().clickable { taps += shown }) }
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
