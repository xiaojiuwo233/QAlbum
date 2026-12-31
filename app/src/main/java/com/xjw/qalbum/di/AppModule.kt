package com.xjw.qalbum.di

import com.xjw.qalbum.access.AccessManager
import com.xjw.qalbum.access.ChatFeatures
import com.xjw.qalbum.access.DirectFileAccess
import com.xjw.qalbum.analytics.Analytics
import com.xjw.qalbum.analytics.directFailed
import com.xjw.qalbum.access.RootFileAccess
import com.xjw.qalbum.access.ShizukuFileAccess
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.DatabaseOpener
import com.xjw.qalbum.data.db.DatabaseSlimmer
import com.xjw.qalbum.data.db.StatsCache
import com.xjw.qalbum.data.preferences.LastRuleStats
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.domain.model.AccessMode
import com.xjw.qalbum.service.cleanup.ArchiveManager
import com.xjw.qalbum.service.cleanup.CompressDemo
import com.xjw.qalbum.service.cleanup.CompressionCoordinator
import com.xjw.qalbum.service.cleanup.QuarantineManager
import com.xjw.qalbum.service.cleanup.ImageFileManager
import com.xjw.qalbum.service.cleanup.OriginalCompressor
import com.xjw.qalbum.service.cleanup.rules.CleanupRunner
import com.xjw.qalbum.fileops.FileOpsClient
import com.xjw.qalbum.qq.QqSentPreviewLinker
import com.xjw.qalbum.service.indexer.ImageSizeBackfill
import com.xjw.qalbum.service.indexer.ScanController
import com.xjw.qalbum.service.indexer.ScanPipeline
import com.xjw.qalbum.service.indexer.transport.ScanTransportFactory
import com.xjw.qalbum.service.work.BackgroundTasks
import com.xjw.qalbum.ui.dashboard.DashboardViewModel
import com.xjw.qalbum.ui.gallery.GalleryViewModel
import com.xjw.qalbum.qq.QqSourceRepository
import com.xjw.qalbum.service.cleanup.QqCacheCleaner
import com.xjw.qalbum.service.cleanup.rules.ScheduledCleanup
import com.xjw.qalbum.ui.sources.QqSourcesViewModel
import com.xjw.qalbum.service.demo.DemoMode
import com.xjw.qalbum.service.storage.StorageMaintenance
import com.xjw.qalbum.service.update.AppUpdates
import com.xjw.qalbum.service.update.UpdateChecker
import com.xjw.qalbum.service.video.VideoLibrary
import com.xjw.qalbum.ui.cleanup.CleanupViewModel
import com.xjw.qalbum.ui.cleanup.QqCacheViewModel
import com.xjw.qalbum.ui.cleanup.RecycleBinViewModel
import com.xjw.qalbum.ui.cleanup.RulePreviewViewModel
import com.xjw.qalbum.ui.detail.ImageDetailViewModel
import com.xjw.qalbum.ui.imageloading.FdFastPath
import com.xjw.qalbum.ui.imageloading.ImageTileSources
import com.xjw.qalbum.ui.imageloading.buildImageLoader
import com.xjw.qalbum.ui.logs.LogViewModel
import com.xjw.qalbum.ui.settings.SettingsViewModel
import com.xjw.qalbum.ui.settings.StorageViewModel
import com.xjw.qalbum.ui.sources.QqSourceBrowseViewModel
import com.xjw.qalbum.ui.video.VideoViewModel
import com.xjw.qalbum.worker.IncrementalScanWorker
import com.xjw.qalbum.worker.QuarantinePurgeWorker
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import org.koin.androidx.workmanager.dsl.worker
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import timber.log.Timber

val appModule = module {

    // ---- 数据 ----

    single { AppDatabase.build(get()) }
    // 需要升级时启动后立即打开数据库
    single { DatabaseOpener(context = get(), db = get(), tasks = get(), appScope = get()) }
    single { get<AppDatabase>().imageDao() }
    single { get<AppDatabase>().cleanupDao() }
    single { get<AppDatabase>().dirSnapshotDao() }
    single { get<AppDatabase>().qqSourceDao() }

    single { SettingsRepository(get(), appScope = get()) }

    // 应用范围的协程，用于离开页面也要完成的写入；未捕获的异常会让应用崩溃，这里统一记日志
    single {
        CoroutineScope(
            SupervisorJob() + Dispatchers.IO +
                CoroutineExceptionHandler { _, t -> Timber.e(t, "appScope 后台任务失败") }
        )
    }

    single { BackgroundTasks(context = get()) }

    single { Analytics(backend = get(), settings = get(), scope = get(), images = get()) }

    // ---- 文件访问 ----

    single { ShizukuFileAccess { get<FileOpsClient>().bind(AccessMode.SHIZUKU) } }
    single { RootFileAccess() }
    single { DirectFileAccess(context = get(), settings = get()) { operation, error -> get<Analytics>().directFailed(operation, error) } }
    single { AccessManager(get(), get<ShizukuFileAccess>(), get<RootFileAccess>(), get()) }
    single { ChatFeatures(settings = get(), sources = get()) }

    // ---- 索引服务 ----

    single { FileOpsClient(context = get(), direct = get()) }
    single { ScanTransportFactory(accessManager = get(), fileOpsClient = get()) }
    single {
        val archive = get<ArchiveManager>()
        val database = get<AppDatabase>()
        ScanPipeline(
            db = get(),
            imageDao = get(),
            dirSnapshotDao = get(),
            openTransport = get<ScanTransportFactory>()::create,
            // 扫描结束后：预览并回原图那一家，归档补齐，再处理自动归档名单
            afterScan = { QqSentPreviewLinker.mergeFamilies(database); archive.sync(); archive.applyAutoArchive() },
        )
    }
    single {
        val transports = get<ScanTransportFactory>()
        ImageSizeBackfill(
            imageDao = get(), openTransport = transports::create, tasks = get(), appScope = get(),
        )
    }
    single { ScanController(settings = get(), pipeline = get(), tasks = get(), sizeBackfill = get(), statsCache = get(), analytics = get()) }

    // ---- 清理 ----

    single {
        QuarantineManager(
            context = get(),
            accessManager = get(),
            db = get(),
            imageDao = get(),
            cleanupDao = get(),
            settings = get(),
            fileOpsClient = get(),
            archive = get(),
            statsCache = get(),
            analytics = get(),
        )
    }
    single { ArchiveManager(db = get(), settings = get(), appScope = get(), analytics = get()) }
    single { StatsCache(db = get(), scope = get()) }
    single { LastRuleStats(context = get()) }
    single { ImageFileManager(context = get(), accessManager = get(), imageDao = get(), analytics = get()) }
    single { OriginalCompressor(context = get(), db = get(), accessManager = get(), fileOpsClient = get(), settings = get()) }
    single { CleanupRunner(quarantine = get(), compressor = get(), tasks = get(), appScope = get(), statsCache = get(), analytics = get()) }
    single {
        val runner = get<CleanupRunner>()
        val quarantine = get<QuarantineManager>()
        ScheduledCleanup(
            settings = get(), db = get(), accessError = quarantine::fileAccessError, updateSources = { get<QqSourceRepository>().refreshAndWait() },
            trash = runner::trashNow, analytics = get(),
        )
    }
    single {
        CompressionCoordinator(
            db = get(), compressor = get(), runner = get(), settings = get(), tasks = get(), appScope = get(), demo = get(), analytics = get(),
        )
    }
    single { CompressDemo(context = get()) }
    single { QqCacheCleaner(accessManager = get(), fileOpsClient = get(), settings = get(), analytics = get()) }
    single {
        VideoLibrary(
            context = get(), db = get(), accessManager = get(), fileOpsClient = get(), settings = get(), analytics = get(),
        )
    }
    single {
        QqSourceRepository(
            context = get(), db = get(), settings = get(), client = get(), quarantine = get(), appScope = get(), tasks = get(),
            archive = get(), statsCache = get(), analytics = get(),
        )
    }

    single { DatabaseSlimmer(context = get(), db = get()) }
    single {
        StorageMaintenance(
            slimmer = get(), sources = get(), statsCache = get(), tasks = get(), imageLoader = get(), appScope = get(), analytics = get(),
        )
    }

    // ---- 图片加载，App.onCreate 里设为全局的 ----

    single { FdFastPath(accessManager = get(), bind = get<FileOpsClient>()::bind) }
    single {
        val demo = get<DemoMode>()
        buildImageLoader(context = get(), accessManager = get(), fastPath = get(), demo = demo).also { loader ->
            // 切换演示模式后清掉内存里的图，避免取到另一种
            get<CoroutineScope>().launch { demo.enabled.drop(1).collect { loader.memoryCache?.clear() } }
        }
    }
    single { ImageTileSources(imageLoader = get(), fastPath = get(), demo = get()) }

    single { DemoMode(settings = get(), scope = get()) }

    single { UpdateChecker() }
    single { AppUpdates(checker = get(), scope = get(), analytics = get()) }

    // ---- ViewModel ----

    viewModel {
        SettingsViewModel(
            context = get(),
            settings = get(),
            accessManager = get(),
            scanController = get(),
            appScope = get(),
            compressDemo = get(),
            chatFeatures = get(),
            cleanupScheduler = get(),
            analytics = get(),
        )
    }
    viewModel {
        DashboardViewModel(
            images = get(),
            scanController = get(),
            cleanupDao = get(),
            backups = get<AppDatabase>().originalBackupDao(),
            chatFeatures = get(),
        )
    }
    viewModel {
        GalleryViewModel(
            db = get(),
            imageFileManager = get(),
            quarantineManager = get(),
            archive = get(),
            settings = get(),
            appScope = get(),
            tasks = get(),
            chatFeatures = get(),
            demo = get(),
        )
    }
    viewModel {
        ImageDetailViewModel(
            db = get(),
            imageFileManager = get(),
            quarantineManager = get(),
            archive = get(),
            settings = get(),
            compressor = get(),
            compression = get(),
            demo = get(),
            appScope = get(),
        )
    }
    viewModel {
        CleanupViewModel(
            db = get(),
            runner = get(),
            archive = get(),
            settings = get(),
            statsCache = get(),
            lastStats = get(),
            chatFeatures = get(),
        )
    }
    viewModel {
        RecycleBinViewModel(
            db = get(),
            quarantine = get(),
            compressor = get(),
            archive = get(),
            settings = get(),
            tasks = get(),
            appScope = get(),
            statsCache = get(),
            demo = get(),
            analytics = get(),
        )
    }
    viewModel { params ->
        RulePreviewViewModel(
            ruleId = params.get(),
            db = get(),
            runner = get(),
            compression = get(),
            compressor = get(),
            archive = get(),
            imageFiles = get(),
            settings = get(),
            appScope = get(),
            statsCache = get(),
            demo = get(),
        )
    }
    viewModel {
        QqCacheViewModel(cleaner = get(), tasks = get(), appScope = get(), demo = get())
    }
    viewModel {
        VideoViewModel(db = get(), library = get(), settings = get(), tasks = get(), appScope = get(), demo = get())
    }
    viewModel { StorageViewModel(maintenance = get()) }
    viewModel { LogViewModel(settings = get(), appScope = get()) }
    viewModel { QqSourcesViewModel(repository = get(), settings = get(), chatFeatures = get(), demo = get()) }
    viewModel { params ->
        QqSourceBrowseViewModel(
            target = params.get(),
            repository = get(),
            settings = get(),
            imageFiles = get(),
            quarantine = get(),
            archive = get(),
            appScope = get(),
            tasks = get(),
            demo = get(),
        )
    }

    // ---- Worker ----

    worker { IncrementalScanWorker(get(), get()) }
    worker { QuarantinePurgeWorker(get(), get()) }
}
