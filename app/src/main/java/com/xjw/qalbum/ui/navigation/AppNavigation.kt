package com.xjw.qalbum.ui.navigation

import androidx.compose.animation.AnimatedContentScope
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.navigation.NamedNavArgument
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.xjw.qalbum.analytics.Analytics
import com.xjw.qalbum.analytics.screenName
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.ui.anim.TransitionPage
import com.xjw.qalbum.ui.anim.aboveSharedImages
import com.xjw.qalbum.ui.anim.fadeThroughEnter
import com.xjw.qalbum.ui.anim.fadeThroughExit
import com.xjw.qalbum.ui.anim.imageDetailEnter
import com.xjw.qalbum.ui.anim.imageDetailExit
import com.xjw.qalbum.ui.anim.sharedAxisXEnter
import com.xjw.qalbum.ui.anim.sharedAxisXExit
import com.xjw.qalbum.ui.anim.sharedAxisXPopEnter
import com.xjw.qalbum.ui.anim.sharedAxisXPopExit
import com.xjw.qalbum.ui.cleanup.CleanupScreen
import com.xjw.qalbum.ui.dashboard.DashboardScreen
import com.xjw.qalbum.ui.detail.ImageDetailScreen
import com.xjw.qalbum.ui.gallery.ArchiveScreen
import com.xjw.qalbum.ui.gallery.GalleryScreen
import com.xjw.qalbum.ui.gallery.GalleryViewModel
import com.xjw.qalbum.data.db.dao.ImageDao
import com.xjw.qalbum.ui.logs.LogScreen
import com.xjw.qalbum.ui.onboarding.AgreementScreen
import com.xjw.qalbum.ui.onboarding.AgreementUpdateScreen
import com.xjw.qalbum.ui.onboarding.OnboardingScreen
import com.xjw.qalbum.ui.onboarding.needsAgreement
import com.xjw.qalbum.ui.onboarding.needsOnboarding
import com.xjw.qalbum.ui.settings.AboutSettingsScreen
import com.xjw.qalbum.ui.settings.AccessSettingsScreen
import com.xjw.qalbum.ui.settings.AppearanceSettingsScreen
import com.xjw.qalbum.ui.settings.CleanupSettingsScreen
import com.xjw.qalbum.ui.settings.CompressSettingsScreen
import com.xjw.qalbum.ui.settings.GallerySettingsScreen
import com.xjw.qalbum.ui.settings.ScanSettingsScreen
import com.xjw.qalbum.ui.settings.SettingsCategory
import com.xjw.qalbum.ui.settings.SettingsScreen
import com.xjw.qalbum.ui.settings.StorageSettingsScreen
import com.xjw.qalbum.ui.sources.QqSourceBrowseScreen
import com.xjw.qalbum.ui.sources.QqSourcesScreen
import com.xjw.qalbum.ui.sources.SourceBrowseTarget
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

/** 应用的导航。NavHost 始终铺满，不随底栏显隐改变内边距；进入二级页、清理子页或多选时隐藏底栏 */
@Composable
fun AppNavigation() {
    val settings = koinInject<SettingsRepository>()
    val imageDao = koinInject<ImageDao>()
    // 先判断是否要显示引导或新协议，之前不画，避免先闪一下概览
    val startRoute by produceState<String?>(null) {
        value = when {
            needsOnboarding(settings, imageDao) -> ONBOARDING_ROUTE
            needsAgreement(settings) -> AGREEMENT_UPDATE_ROUTE
            else -> NavDestination.Dashboard.route
        }
    }
    val start = startRoute ?: return
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val analytics = koinInject<Analytics>()
    LaunchedEffect(currentRoute) { currentRoute?.let(::screenName)?.let(analytics::screen) }
    val currentDestination = NavDestination.fromRoute(currentRoute)
    // 清理子页与图库多选时隐藏底栏
    var cleanupSubPage by remember { mutableStateOf(false) }
    // 从概览直接打开回收站
    var openRecycleBin by remember { mutableStateOf(false) }
    var gallerySelecting by remember { mutableStateOf(false) }
    val showBottomBar = currentRoute in bottomBarRoutes &&
        !(currentRoute == NavDestination.Cleanup.route && cleanupSubPage) &&
        !(currentRoute == NavDestination.Gallery.route && gallerySelecting)
    val density = LocalDensity.current
    val secondaryPadding = WindowInsets.navigationBars.asPaddingValues()
    var bottomBarHeight by remember(density) { mutableStateOf(64.dp + secondaryPadding.calculateBottomPadding()) }
    // 底部留白不随底栏动画变化，网格位置才稳定
    val contentPadding = PaddingValues(bottom = bottomBarHeight)

    val slideSpec = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
    val fadeSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val scaleSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    // 看图转场：true 从缩略图放大，false 缩放进入
    val sharedTransition by settings.detailSharedTransition.collectAsState(initial = true)
    // 看图转场进行中，顶栏与底栏画在图片上面。用状态传给页面：已经返回的页面不再更新参数
    val visibleEntries by navController.visibleEntries.collectAsState()
    val imageTransition by remember { derivedStateOf { sharedTransition && visibleEntries.size > 1 && visibleEntries.any { it.isImage() } } }

    // 返回键与返回手势用同一套动画，不指定手势的，导航库会把整页缩小且不淡出
    val popEnter: AnimatedContentTransitionScope<NavBackStackEntry>.() -> EnterTransition = {
        when {
            // 从看图返回：没有共享元素时图库立即垫底，避免黑屏
            initialState.isImage() -> if (sharedTransition) fadeIn(fadeSpec) else EnterTransition.None
            targetState.isImage() -> if (sharedTransition) fadeIn(fadeSpec) else imageDetailEnter(fadeSpec, scaleSpec)
            isContainerTransition() -> fadeIn(fadeSpec)
            involvesSecondary() -> sharedAxisXPopEnter(slideSpec, fadeSpec)
            else -> fadeThroughEnter()
        }
    }
    val popExit: AnimatedContentTransitionScope<NavBackStackEntry>.() -> ExitTransition = {
        when {
            initialState.isImage() -> if (sharedTransition) fadeOut(fadeSpec) else imageDetailExit(fadeSpec, scaleSpec)
            targetState.isImage() -> fadeOut(fadeSpec)
            isContainerTransition() -> fadeOut(fadeSpec)
            involvesSecondary() -> sharedAxisXPopExit(slideSpec, fadeSpec)
            else -> fadeThroughExit()
        }
    }

    SharedTransitionLayout {
        Box(Modifier.fillMaxSize()) {
            NavHost(
                navController = navController,
                startDestination = start,
                enterTransition = {
                    when {
                        targetState.isImage() -> if (sharedTransition) fadeIn(fadeSpec) else imageDetailEnter(fadeSpec, scaleSpec)
                        initialState.isImage() -> fadeIn(fadeSpec)
                        isContainerTransition() -> fadeIn(fadeSpec)
                        involvesSecondary() -> sharedAxisXEnter(slideSpec, fadeSpec)
                        else -> fadeThroughEnter()
                    }
                },
                exitTransition = {
                    when {
                        initialState.isImage() -> if (sharedTransition) fadeOut(fadeSpec) else imageDetailExit(fadeSpec, scaleSpec)
                        targetState.isImage() -> fadeOut(fadeSpec)
                        isContainerTransition() -> fadeOut(fadeSpec)
                        involvesSecondary() -> sharedAxisXExit(slideSpec, fadeSpec)
                        else -> fadeThroughExit()
                    }
                },
                popEnterTransition = popEnter,
                popExitTransition = popExit,
                predictivePopEnterTransition = { popEnter() },
                predictivePopExitTransition = { popExit() },
            ) {
                page(ONBOARDING_ROUTE) {
                    OnboardingScreen(
                        onDone = {
                            // 从其他页面打开的返回原页，第一次打开的进概览
                            if (navController.previousBackStackEntry != null) {
                                navController.popBackStack()
                            } else {
                                navController.navigate(NavDestination.Dashboard.route) {
                                    popUpTo(ONBOARDING_ROUTE) { inclusive = true }
                                }
                            }
                        },
                    )
                }
                page(AGREEMENT_ROUTE) {
                    AgreementScreen(onBack = { navController.popBackStack() })
                }
                page(AGREEMENT_UPDATE_ROUTE) {
                    AgreementUpdateScreen(
                        onAgreed = {
                            navController.navigate(NavDestination.Dashboard.route) {
                                popUpTo(AGREEMENT_UPDATE_ROUTE) { inclusive = true }
                            }
                        },
                    )
                }
                page(NavDestination.Dashboard.route) {
                    DashboardScreen(
                        contentPadding = contentPadding,
                        onOpenAccessSettings = { navController.navigate(SettingsCategory.ACCESS.route) },
                        onOpenGuide = { navController.navigate(ONBOARDING_ROUTE) },
                        onOpenSources = { navController.navigate(QQ_SOURCES_ROUTE) },
                        onOpenRecycleBin = {
                            openRecycleBin = true
                            navController.navigate(NavDestination.Cleanup.route) {
                                popUpTo(NavDestination.Dashboard.route) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                    )
                }
                page(NavDestination.Gallery.route) {
                    GalleryScreen(
                        contentPadding = contentPadding,
                        onImageClick = { id -> navController.navigate("image/$id") },
                        onOpenArchive = { navController.navigate("archive") },
                        onOpenSources = { navController.navigate(QQ_SOURCES_ROUTE) },
                        onSelectionModeChange = { gallerySelecting = it },
                        sharedScope = this@SharedTransitionLayout,
                        animatedScope = this,
                        imageShared = sharedTransition,
                        imageTransition = imageTransition,
                    )
                }
                page("archive") {
                    ArchiveScreen(
                        contentPadding = secondaryPadding,
                        onBack = { navController.popBackStack() },
                        onImageClick = { id -> navController.navigate("archive/image/$id") },
                        sharedScope = this@SharedTransitionLayout,
                        animatedScope = this,
                        imageShared = sharedTransition,
                        imageTransition = imageTransition,
                    )
                }
                page(QQ_SOURCES_ROUTE) {
                    QqSourcesScreen(
                        onBack = { navController.popBackStack() },
                        onBrowse = { target -> navController.navigate(target.route()) },
                    )
                }
                page(
                    route = "$QQ_SOURCES_ROUTE/{kind}/{key}",
                    arguments = listOf(
                        navArgument("kind") { type = NavType.StringType },
                        navArgument("key") { type = NavType.StringType },
                    ),
                ) { entry ->
                    val target = SourceBrowseTarget.fromArgs(
                        entry.arguments?.getString("kind"),
                        entry.arguments?.getString("key"),
                    )
                    QqSourceBrowseScreen(
                        target = target,
                        onBack = { navController.popBackStack() },
                        onBrowse = { next -> navController.navigate(next.route()) },
                    )
                }
                page(NavDestination.Cleanup.route) {
                    CleanupScreen(
                        contentPadding = contentPadding,
                        onOpenSources = { navController.navigate(QQ_SOURCES_ROUTE) },
                        onSubPageChange = { cleanupSubPage = it },
                        openRecycleBin = openRecycleBin,
                        onRecycleBinOpened = { openRecycleBin = false },
                    )
                }
                page(NavDestination.Settings.route) {
                    SettingsScreen(
                        contentPadding = contentPadding,
                        onOpenCategory = { category -> navController.navigate(category.route) },
                        sharedScope = this@SharedTransitionLayout,
                        animatedScope = this,
                    )
                }
                page(SettingsCategory.ACCESS.route) {
                    AccessSettingsScreen(
                        onBack = { navController.popBackStack() },
                        sharedScope = this@SharedTransitionLayout,
                        animatedScope = this,
                    )
                }
                page(SettingsCategory.SCAN.route) {
                    ScanSettingsScreen(
                        onBack = { navController.popBackStack() },
                        sharedScope = this@SharedTransitionLayout,
                        animatedScope = this,
                    )
                }
                page(SettingsCategory.CLEANUP.route) {
                    CleanupSettingsScreen(
                        onBack = { navController.popBackStack() },
                        sharedScope = this@SharedTransitionLayout,
                        animatedScope = this,
                    )
                }
                page(SettingsCategory.COMPRESS.route) {
                    CompressSettingsScreen(
                        onBack = { navController.popBackStack() },
                        sharedScope = this@SharedTransitionLayout,
                        animatedScope = this,
                    )
                }
                page(SettingsCategory.APPEARANCE.route) {
                    AppearanceSettingsScreen(
                        onBack = { navController.popBackStack() },
                        sharedScope = this@SharedTransitionLayout,
                        animatedScope = this,
                    )
                }
                page(SettingsCategory.GALLERY.route) {
                    GallerySettingsScreen(
                        onBack = { navController.popBackStack() },
                        sharedScope = this@SharedTransitionLayout,
                        animatedScope = this,
                    )
                }
                page(SettingsCategory.STORAGE.route) {
                    StorageSettingsScreen(
                        onBack = { navController.popBackStack() },
                        sharedScope = this@SharedTransitionLayout,
                        animatedScope = this,
                    )
                }
                page(SettingsCategory.LOGS.route) {
                    LogScreen(
                        onBack = { navController.popBackStack() },
                        sharedScope = this@SharedTransitionLayout,
                        animatedScope = this,
                    )
                }
                page(SettingsCategory.ABOUT.route) {
                    AboutSettingsScreen(
                        onBack = { navController.popBackStack() },
                        onOpenGuide = { navController.navigate(ONBOARDING_ROUTE) },
                        onOpenAgreement = { navController.navigate(AGREEMENT_ROUTE) },
                        sharedScope = this@SharedTransitionLayout,
                        animatedScope = this,
                    )
                }
                page(
                    route = "image/{imageId}",
                    arguments = listOf(navArgument("imageId") { type = NavType.LongType }),
                ) { entry ->
                    val id = entry.arguments?.getLong("imageId") ?: 0L
                    val gallery = navController.galleryBelow(entry)
                    val sort by gallery.gallerySort.collectAsState()
                    ImageDetailScreen(
                        imageId = id,
                        onBack = { navController.close(entry) },
                        locate = if (sort.order.byDate) null else gallery::locate,
                        sharedScope = if (sharedTransition) this@SharedTransitionLayout else null,
                        animatedScope = this,
                        imageTransition = imageTransition,
                    )
                }
                page(
                    route = "archive/image/{imageId}",
                    arguments = listOf(navArgument("imageId") { type = NavType.LongType }),
                ) { entry ->
                    val id = entry.arguments?.getLong("imageId") ?: 0L
                    val gallery = navController.galleryBelow(entry)
                    val sort by gallery.archiveSort.collectAsState()
                    ImageDetailScreen(
                        imageId = id,
                        archiveOnly = true,
                        onBack = { navController.close(entry) },
                        locate = if (sort.byDate) null else gallery::locateArchived,
                        sharedScope = if (sharedTransition) this@SharedTransitionLayout else null,
                        animatedScope = this,
                        imageTransition = imageTransition,
                    )
                }
            }
            AnimatedVisibility(
                visible = showBottomBar,
                enter = slideInVertically(slideSpec) { it } + fadeIn(fadeSpec),
                exit = slideOutVertically(slideSpec) { it } + fadeOut(fadeSpec),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .aboveSharedImages(if (sharedTransition) this@SharedTransitionLayout else null, null, imageTransition),
            ) {
                ShortNavigationBar(
                    modifier = Modifier.onSizeChanged { bottomBarHeight = with(density) { it.height.toDp() } },
                ) {
                    NavDestination.entries.forEach { dest ->
                        val selected = dest == currentDestination
                        ShortNavigationBarItem(
                            selected = selected,
                            onClick = {
                                if (!selected) navController.navigate(dest.route) {
                                    popUpTo(NavDestination.Dashboard.route) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = {
                                Icon(
                                    imageVector = if (selected) dest.filledIcon else dest.outlinedIcon,
                                    contentDescription = null,
                                )
                            },
                            label = { Text(stringResource(dest.labelRes)) },
                        )
                    }
                }
            }
        }
    }
}

/** 注册一个页面 */
private fun NavGraphBuilder.page(
    route: String,
    arguments: List<NamedNavArgument> = emptyList(),
    content: @Composable AnimatedContentScope.(NavBackStackEntry) -> Unit,
) = composable(route, arguments) { entry ->
    // 返回后离开的页面降到 CREATED，手势还没松开时不变
    val lifecycle by entry.lifecycle.currentStateAsState()
    TransitionPage(entry, popped = lifecycle == Lifecycle.State.CREATED) { content(entry) }
}

/** 看图页 [entry] 下面的图库或归档页 */
@Composable
private fun NavController.galleryBelow(entry: NavBackStackEntry): GalleryViewModel =
    koinViewModel(viewModelStoreOwner = remember(entry) { checkNotNull(previousBackStackEntry) })

/** 关闭 [entry]，已经关闭时不会连下面的页面一起关掉 */
private fun NavController.close(entry: NavBackStackEntry) {
    popBackStack(entry.destination.id, inclusive = true)
}

/** 浏览页为 `qq-sources/{kind}/{key}` */
private const val QQ_SOURCES_ROUTE = "qq-sources"

private const val ONBOARDING_ROUTE = "onboarding"

private const val AGREEMENT_ROUTE = "agreement"

/** 协议更新后启动时显示 */
private const val AGREEMENT_UPDATE_ROUTE = "agreement-update"

private fun SourceBrowseTarget.route(): String = "$QQ_SOURCES_ROUTE/${kind.arg}/$key"

private val bottomBarRoutes: Set<String> = NavDestination.entries.map { it.route }.toSet()

private val settingsRoutes: Set<String> =
    setOf(NavDestination.Settings.route) + SettingsCategory.entries.map { it.route }

/** 不在底部导航里的都是二级页 */
private fun NavBackStackEntry.isSecondary(): Boolean =
    (destination.route?.substringBefore("/") ?: "") !in bottomBarRoutes

/** 这次转场是否涉及二级页 */
private fun AnimatedContentTransitionScope<NavBackStackEntry>.involvesSecondary(): Boolean =
    initialState.isSecondary() || targetState.isSecondary()

/** 这次转场是否由容器变换主导 */
private fun AnimatedContentTransitionScope<NavBackStackEntry>.isContainerTransition(): Boolean {
    val from = initialState.destination.route ?: return false
    val to = targetState.destination.route ?: return false
    if (from == to) return false
    if (from in settingsRoutes && to in settingsRoutes) return true
    val gallery = NavDestination.Gallery.route
    val galleryContainers = setOf("archive")
    if (from == gallery && to in galleryContainers) return true
    if (to == gallery && from in galleryContainers) return true
    return false
}

private fun NavBackStackEntry.isImage(): Boolean =
    (destination.route ?: "").let { it.startsWith("image/") || it.startsWith("archive/image/") }
