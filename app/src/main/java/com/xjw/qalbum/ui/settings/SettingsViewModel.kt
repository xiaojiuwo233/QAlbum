package com.xjw.qalbum.ui.settings

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xjw.qalbum.access.AccessManager
import com.xjw.qalbum.access.ChatFeatures
import com.xjw.qalbum.analytics.Analytics
import com.xjw.qalbum.analytics.advancedRisk
import com.xjw.qalbum.analytics.directRequested
import com.xjw.qalbum.analytics.onboardingDone
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.dao.RuleStats
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.domain.model.AccessMode
import com.xjw.qalbum.domain.model.PaletteStyle
import com.xjw.qalbum.domain.model.ScanProgress
import com.xjw.qalbum.domain.model.ThemeMode
import com.xjw.qalbum.domain.model.ThemeSettings
import com.xjw.qalbum.log.AppLog
import com.xjw.qalbum.service.cleanup.CompressDemo
import com.xjw.qalbum.service.cleanup.rules.CleanupRule
import com.xjw.qalbum.service.cleanup.rules.ScheduledCleanup
import com.xjw.qalbum.service.indexer.ScanController
import com.xjw.qalbum.ui.onboarding.AGREEMENT_VERSION
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.File
import kotlinx.coroutines.flow.Flow

/** 设置首页与各二级页共用，每个页面各一个实例 */
class SettingsViewModel(
    private val context: Context,
    private val settings: SettingsRepository,
    private val accessManager: AccessManager,
    private val scanController: ScanController,
    private val appScope: CoroutineScope,
    private val compressDemo: CompressDemo,
    chatFeatures: ChatFeatures,
    private val cleanupScheduler: ScheduledCleanup,
    private val analytics: Analytics? = null,
) : ViewModel() {

    /** 在应用范围里保存：改完常直接返回，页面范围会随之取消 */
    private fun persist(block: suspend () -> Unit) {
        appScope.launch { persistMutex.withLock { block() } }
    }

    private fun <T> Flow<T>.state(initial: T): StateFlow<T> =
        stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), initial)

    // ---- 文件访问 ----

    val accessMode: StateFlow<AccessMode> = settings.accessMode.state(AccessMode.SHIZUKU)

    private val _access = MutableStateFlow<AccessState?>(null)

    /** 检测结果，还没检测时为 null */
    val access: StateFlow<AccessState?> = _access.asStateFlow()

    private val _switchScan = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** 换了访问方式，已开始自动扫描 */
    val switchScan: SharedFlow<Unit> = _switchScan.asSharedFlow()

    private var accessJob: Job? = null

    /**
     * 检测访问方式：授权状态，以及能否读到图片目录。[mode]、[path] 是刚改的、可能还没保存的值。
     * 重新检测时先保留上次的结果，换了方式或 [showProgress] 时才显示检测中
     */
    fun checkAccess(mode: AccessMode? = null, path: String? = null, showProgress: Boolean = false) {
        accessJob?.cancel()
        accessJob = viewModelScope.launch {
            val target = mode ?: settings.accessMode.first()
            val previous = _access.value
            if (showProgress || previous == null || previous.mode != target || previous.checking) {
                _access.value = AccessState(target, checking = true, shizuku = previous?.shizuku?.takeIf { previous.mode == target })
            }
            val state = withContext(Dispatchers.IO) { probeAccess(target, path ?: settings.chatpicPath.first()) }
            _access.value = state
            // 设置没读出来时会先按默认方式检测一次，这种结果不算
            if (target != settings.accessMode.first()) return@launch
            analytics?.accessChecked(target.name.lowercase(), state.resultCode())
            if (state.ready && settings.autoScan.first() && scanController.scanAfterSwitch()) _switchScan.tryEmit(Unit)
        }
    }

    /** 统计用的结果 */
    private fun AccessState.resultCode(): String = when {
        shizuku?.state == ShizukuState.NotInstalled -> "not_installed"
        shizuku?.state == ShizukuState.NotRunning -> "not_running"
        shizuku?.state == ShizukuState.PermissionDenied -> "denied"
        granted == false -> if (mode == AccessMode.SHIZUKU) "unavailable" else "denied"
        folderFound == false -> "no_folder"
        folderReadable == false -> "folder_unreadable"
        else -> "ok"
    }

    private suspend fun probeAccess(mode: AccessMode, path: String): AccessState {
        val provider = accessManager.providerOf(mode)
        val shizuku = if (mode == AccessMode.SHIZUKU) probeShizuku(context) else null
        if (shizuku != null && shizuku.state != ShizukuState.Granted) return AccessState(mode, shizuku = shizuku)
        // 路径可能还没保存，直接访问的授权要按它判断
        val granted = runCatching { if (mode == AccessMode.DIRECT) accessManager.direct.isGranted(path) else provider.isAvailable() }.getOrDefault(false)
        if (!granted) return AccessState(mode, shizuku = shizuku, granted = false, directIssue = directIssue.takeIf { mode == AccessMode.DIRECT })
        val folder = runCatching { provider.exists(path) }.getOrDefault(false)
        val readable = folder && runCatching { provider.canReadPictures(path) }.getOrDefault(false)
        return AccessState(mode, shizuku = shizuku, granted = true, folderFound = folder, folderReadable = readable)
    }

    fun setAccessMode(mode: AccessMode) {
        directIssue = null
        persist { settings.setAccessMode(mode) }
        // 设置还没保存，直接检测选中的方式
        checkAccess(mode)
    }

    /** 在设置里换访问方式，可用后自动扫描一次；首次引导最后会问要不要扫描，用 [setAccessMode] */
    fun switchAccessMode(mode: AccessMode) {
        if (mode != accessMode.value) scanController.onAccessSwitched()
        setAccessMode(mode)
    }

    /** 首次引导时先选上推荐的 Root，选过的不变 */
    fun preselectRoot() = persist { settings.preselectAccessMode(AccessMode.ROOT) }

    // ---- 直接访问的授权 ----

    private var directIssue: DirectIssue? = null

    /** 目录选择页打开的位置 */
    fun directFolder(): Uri? = accessManager.direct.folderToRequest(chatpicPath.value)

    fun onStoragePermission(granted: Boolean) = onDirectResult("permission", if (granted) null else DirectIssue.REFUSED)

    /** 没有选目录时 [folder] 为 null */
    fun onFolderPicked(folder: Uri?) {
        viewModelScope.launch {
            val issue = when {
                folder == null -> DirectIssue.REFUSED
                accessManager.direct.accept(folder, settings.chatpicPath.first()) -> null
                else -> DirectIssue.WRONG_FOLDER
            }
            onDirectResult("folder", issue)
        }
    }

    private fun onDirectResult(via: String, issue: DirectIssue?) {
        directIssue = issue
        analytics?.directRequested(via, issue?.name?.lowercase() ?: "granted")
        checkAccess(AccessMode.DIRECT, showProgress = true)
    }

    val advancedFeatures: StateFlow<Boolean> = settings.advancedFeatures.state(false)

    /** 还没读出来时为 null */
    val advancedRiskAcknowledged: StateFlow<Boolean?> = settings.advancedRiskAcknowledged.state(null)

    fun setAdvancedFeatures(enabled: Boolean) {
        persist { settings.setAdvancedFeatures(enabled) }
    }

    fun enableAdvancedFeatures() {
        analytics?.advancedRisk(confirmed = true)
        persist { settings.enableAdvancedFeatures() }
    }

    fun cancelAdvancedFeatures() {
        analytics?.advancedRisk(confirmed = false)
    }

    fun requestShizuku() {
        requestShizukuPermission()
    }

    /** Shizuku 的状态变化后重新检测 */
    private val shizukuChanged: () -> Unit = {
        if (_access.value?.mode == AccessMode.SHIZUKU) checkAccess(AccessMode.SHIZUKU)
    }
    private val binderReceived = Shizuku.OnBinderReceivedListener { shizukuChanged() }
    private val binderDead = Shizuku.OnBinderDeadListener { shizukuChanged() }
    private val permissionResult = Shizuku.OnRequestPermissionResultListener { _, _ -> shizukuChanged() }

    init {
        runCatching {
            Shizuku.addBinderReceivedListener(binderReceived)
            Shizuku.addBinderDeadListener(binderDead)
            Shizuku.addRequestPermissionResultListener(permissionResult)
        }
    }

    override fun onCleared() {
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceived)
            Shizuku.removeBinderDeadListener(binderDead)
            Shizuku.removeRequestPermissionResultListener(permissionResult)
        }
    }

    // ---- 扫描 ----

    val chatpicPath: StateFlow<String> = settings.chatpicPath.state(SettingsRepository.DEFAULT_CHATPIC_PATH)
    val scanRunning: StateFlow<Boolean> = scanController.running
    val scanProgress: StateFlow<ScanProgress?> = scanController.progress
    val scanAutomatic: StateFlow<Boolean> = scanController.automatic

    val autoScan: StateFlow<Boolean> = settings.autoScan.state(true)
    val autoScanLast: StateFlow<String?> = settings.autoScanLast.state(null)

    fun setAutoScan(enabled: Boolean) = persist { settings.setAutoScan(enabled) }

    /** 空的不保存，返回是否已保存 */
    fun setChatpicPath(path: String): Boolean {
        val trimmed = path.trim()
        if (trimmed.isBlank()) return false
        persist { settings.setChatpicPath(trimmed) }
        return true
    }

    fun startFullScan() = scanController.startFullScan()
    fun startIncrementalScan() = scanController.startIncrementalScan()
    fun startDeepVerify() = scanController.startDeepVerify()
    fun cancelScan() = scanController.cancel()

    // ---- 清理与回收站 ----

    val quarantineRetentionDays: StateFlow<Int> = settings.quarantineRetentionDays.state(30)

    fun setQuarantineRetentionDays(days: Int) {
        persist { settings.setQuarantineRetentionDays(days) }
    }

    /** 每周自动执行的规则 */
    val scheduledCleanup: StateFlow<Set<String>> = settings.scheduledCleanupRules.state(emptySet())

    /** 没有执行过时为 null */
    val scheduledCleanupLast: StateFlow<String?> = settings.scheduledCleanupLast.state(null)

    /** 能定时执行的规则及其当前参数 */
    val scheduledRules: StateFlow<List<Pair<CleanupRule, String>>> = combine(
        combine(
            ScheduledCleanup.eligible.map { rule ->
                settings.cleanupRuleParam(rule.id).map { value ->
                    rule to (rule.option(value ?: rule.defaultOption) ?: rule.option(rule.defaultOption))?.subtitle.orEmpty()
                }
            },
        ) { it.toList() },
        chatFeatures.available,
    ) { rules, chat -> rules.filter { (rule, _) -> chat || rule !in CleanupRule.chat } }
        .state(emptyList())

    fun setScheduledCleanup(ruleId: String, enabled: Boolean) {
        persist { settings.setScheduledCleanupRule(ruleId, enabled) }
    }

    /** 现在执行会移入多少 */
    suspend fun scheduledRulePreview(rule: CleanupRule): RuleStats = withContext(Dispatchers.IO) { cleanupScheduler.preview(rule) }

    // ---- 原图压缩 ----

    val compressQuality: StateFlow<Int> = settings.compressQuality.state(SettingsRepository.DEFAULT_COMPRESS_QUALITY)
    val compressMaxSide: StateFlow<Int> = settings.compressMaxSide.state(SettingsRepository.DEFAULT_COMPRESS_MAX_SIDE)
    val compressKeepOriginal: StateFlow<Boolean> = settings.compressKeepOriginal.state(true)
    val compressCompare: StateFlow<Boolean> = settings.compressCompare.state(true)

    fun setCompressQuality(quality: Int) = persist { settings.setCompressQuality(quality) }
    fun setCompressMaxSide(side: Int) = persist { settings.setCompressMaxSide(side) }
    fun setCompressKeepOriginal(keep: Boolean) = persist { settings.setCompressKeepOriginal(keep) }
    fun setCompressCompare(enabled: Boolean) = persist { settings.setCompressCompare(enabled) }

    /** 内置照片按当前质量压缩一次 */
    val compressDemoResult: StateFlow<CompressDemo.Result?> = settings.compressQuality
        .mapLatest { compressDemo.render(it) }
        .state(null)

    // ---- 外观 ----

    val theme: StateFlow<ThemeSettings> = settings.themeSettings.state(ThemeSettings())

    fun setThemeMode(mode: ThemeMode) = persist { settings.setThemeMode(mode) }
    fun setDynamicColor(enabled: Boolean) = persist { settings.setDynamicColorEnabled(enabled) }
    fun setSeedColor(color: Int) = persist { settings.setSeedColor(color) }
    fun setPaletteStyle(style: PaletteStyle) = persist { settings.setPaletteStyle(style) }
    fun setPureBlack(enabled: Boolean) = persist { settings.setPureBlack(enabled) }

    // ---- 图库 ----

    val galleryStackVariants: StateFlow<Boolean> = settings.galleryStackVariants.state(true)
    val fastScrollEnabled: StateFlow<Boolean> = settings.fastScrollEnabled.state(true)
    val archiveVisible: StateFlow<Boolean> = settings.archiveVisible.state(false)
    val detailSharedTransition: StateFlow<Boolean> = settings.detailSharedTransition.state(true)
    val exportSubdirs: StateFlow<List<String>> = settings.exportSubdirs.state(emptyList())

    fun setGalleryStackVariants(enabled: Boolean) = persist { settings.setGalleryStackVariants(enabled) }
    fun setFastScrollEnabled(enabled: Boolean) = persist { settings.setFastScrollEnabled(enabled) }
    fun setArchiveVisible(visible: Boolean) = persist { settings.setArchiveVisible(visible) }
    fun setDetailSharedTransition(enabled: Boolean) = persist { settings.setDetailSharedTransition(enabled) }

    fun addExportSubdir(name: String) = settings.addExportSubdir(name)
    fun removeExportSubdir(name: String) = settings.removeExportSubdir(name)

    // ---- 首页摘要 ----

    /** 数据库与日志的大小 */
    val footprint: StateFlow<Footprint?> = MutableStateFlow<Footprint?>(null).also { flow ->
        viewModelScope.launch(Dispatchers.IO) {
            val db = context.getDatabasePath(AppDatabase.DB_NAME)
            flow.value = Footprint(db.length() + File(db.path + "-wal").length(), AppLog.diskSizeBytes())
        }
    }

    data class Footprint(val databaseBytes: Long, val logBytes: Long)

    val detailedLog: StateFlow<Boolean> = settings.detailedLog.state(false)

    fun acceptAgreement() = persist { settings.setAgreementVersion(AGREEMENT_VERSION) }

    /** [scan] 为真时开始扫描 */
    fun finishOnboarding(scan: Boolean) {
        val access = _access.value
        analytics?.onboardingDone(scan, (access?.mode ?: AccessMode.SHIZUKU).name.lowercase(), access?.ready == true)
        persist { settings.setOnboardingDone(true) }
    }

    companion object {
        /** 各页面共用，避免先后写入乱序 */
        private val persistMutex = Mutex()
    }
}

/** 申请直接访问没有成功的原因：没有授权，或选了别的目录 */
enum class DirectIssue { REFUSED, WRONG_FOLDER }

/** [granted] 为 null 表示还没检测到这一步；[folderFound] 能否找到图片目录，[folderReadable] 能否列出内容 */
data class AccessState(
    val mode: AccessMode,
    val checking: Boolean = false,
    val shizuku: ShizukuStatus? = null,
    val granted: Boolean? = null,
    val folderFound: Boolean? = null,
    val folderReadable: Boolean? = null,
    val directIssue: DirectIssue? = null,
) {
    /** 可以扫描与清理 */
    val ready: Boolean get() = granted == true && folderFound == true && folderReadable == true
}
