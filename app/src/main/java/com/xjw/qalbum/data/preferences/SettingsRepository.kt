package com.xjw.qalbum.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.xjw.qalbum.analytics.onOff
import com.xjw.qalbum.analytics.ruleKey
import com.xjw.qalbum.domain.model.AccessMode
import com.xjw.qalbum.domain.model.GallerySort
import com.xjw.qalbum.domain.model.PaletteStyle
import com.xjw.qalbum.domain.model.SourceFacetOrder
import com.xjw.qalbum.domain.model.SourceSort
import com.xjw.qalbum.domain.model.ThemeMode
import com.xjw.qalbum.domain.model.ThemeSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.IOException

// 文件损坏时换成空配置，否则每次读取都抛异常，应用一打开就崩溃
private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "qalbum_settings",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/** 用户设置，保存在 DataStore */
class SettingsRepository(
    private val context: Context,
    private val appScope: CoroutineScope,
    private val ds: DataStore<Preferences> = context.dataStore,
) {

    // 读取失败时回退到默认值，异常不能传给收集设置的页面
    private val prefsData: Flow<Preferences> = ds.data.catch { e ->
        if (e is IOException) {
            Timber.e(e, "读取设置失败，回退默认值")
            emit(emptyPreferences())
        } else {
            throw e
        }
    }

    private val cleanupJson = Json { ignoreUnknownKeys = true }

    private val _userChanges = MutableSharedFlow<SettingChange>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** 用户在界面上改的设置，供统计用：开关记 on / off，目录只记改过、不记内容 */
    val userChanges: SharedFlow<SettingChange> = _userChanges.asSharedFlow()

    private suspend fun <T> setByUser(key: Preferences.Key<T>, value: T, reported: String? = value.toString(), name: String = key.name) {
        var changed = false
        ds.edit { prefs ->
            changed = prefs[key] != value
            prefs[key] = value
        }
        if (changed) _userChanges.tryEmit(SettingChange(name, reported))
    }

    val accessMode: Flow<AccessMode> = prefsData.map { prefs ->
        val raw = prefs[Keys.ACCESS_MODE] ?: AccessMode.SHIZUKU.name
        runCatching { AccessMode.valueOf(raw) }.getOrDefault(AccessMode.SHIZUKU)
    }

    suspend fun setAccessMode(mode: AccessMode) = setByUser(Keys.ACCESS_MODE, mode.name, mode.name.lowercase())

    /** 还没选过时先选上 [mode] */
    suspend fun preselectAccessMode(mode: AccessMode) {
        ds.edit { if (Keys.ACCESS_MODE !in it) it[Keys.ACCESS_MODE] = mode.name }
    }

    // ---- 扫描路径 ----

    val chatpicPath: Flow<String> = prefsData.map { it[Keys.CHATPIC_PATH] ?: DEFAULT_CHATPIC_PATH }

    // 来源不完整时，共用的判断不能当真，所以跨进程保留
    val qqSourcesComplete: Flow<Boolean> = prefsData.map { it[Keys.QQ_SOURCES_COMPLETE] ?: false }

    /** 上次读取时没读成的账号与原因，都读到了为 null */
    val qqSourcesProblem: Flow<String?> = prefsData.map { it[Keys.QQ_SOURCES_PROBLEM] }

    suspend fun setQqSourcesComplete(complete: Boolean, problem: String? = null) {
        ds.edit {
            it[Keys.QQ_SOURCES_COMPLETE] = complete
            if (problem == null) it.remove(Keys.QQ_SOURCES_PROBLEM) else it[Keys.QQ_SOURCES_PROBLEM] = problem
        }
    }

    /** 上次完整读取时的解析规则版本（QqPictureCodec.PARSE_VERSION），旧了要重新完整读取一次 */
    val qqParseVersion: Flow<Int> = prefsData.map { it[Keys.QQ_PARSE_VERSION] ?: 0 }

    suspend fun setQqParseVersion(version: Int) {
        ds.edit { it[Keys.QQ_PARSE_VERSION] = version }
    }

    /** 读取聊天来源开始时各表的位置（见 QqReadBaseline）；中途退出时留着，下次从这里补起 */
    val qqReadBaseline: Flow<String?> = prefsData.map { it[Keys.QQ_READ_BASELINE] }

    suspend fun setQqReadBaseline(value: String?) {
        ds.edit { if (value == null) it.remove(Keys.QQ_READ_BASELINE) else it[Keys.QQ_READ_BASELINE] = value }
    }

    /** 每天充电时自动读取聊天来源里的新消息，默认关闭 */
    val qqAutoRefresh: Flow<Boolean> = prefsData.map { it[Keys.QQ_AUTO_REFRESH] ?: false }

    suspend fun setQqAutoRefresh(enabled: Boolean) = setByUser(Keys.QQ_AUTO_REFRESH, enabled, onOff(enabled))

    suspend fun setChatpicPath(path: String) {
        // 不能存空路径：扫描会把全部目录判为消失，图库瞬间清空
        val normalized = path.trim().trimEnd('/')
        if (normalized.isBlank()) return
        setByUser(Keys.CHATPIC_PATH, normalized, if (normalized == DEFAULT_CHATPIC_PATH) "default" else "custom")
    }

    // ---- 回收站保留时长 ----

    val quarantineRetentionDays: Flow<Int> = prefsData.map { it[Keys.QUARANTINE_DAYS] ?: 30 }

    suspend fun setQuarantineRetentionDays(days: Int) = setByUser(Keys.QUARANTINE_DAYS, days)

    // ---- 清理规则与原图压缩 ----

    /** 清理规则上次选的参数，没选过为 null */
    fun cleanupRuleParam(ruleId: String): Flow<Int?> = prefsData.map { it[ruleParamKey(ruleId)] }

    suspend fun setCleanupRuleParam(ruleId: String, value: Int) =
        setByUser(ruleParamKey(ruleId), value, name = "cleanup_rule_${ruleKey(ruleId)}")

    private fun ruleParamKey(ruleId: String) = intPreferencesKey("cleanup_rule_$ruleId")

    /** 每周自动清理的规则，默认都不选 */
    val scheduledCleanupRules: Flow<Set<String>> = prefsData.map { it[Keys.SCHEDULED_CLEANUP] ?: emptySet() }

    suspend fun setScheduledCleanupRule(ruleId: String, enabled: Boolean) {
        var changed = false
        ds.edit { prefs ->
            val current = prefs[Keys.SCHEDULED_CLEANUP] ?: emptySet()
            changed = (ruleId in current) != enabled
            prefs[Keys.SCHEDULED_CLEANUP] = if (enabled) current + ruleId else current - ruleId
        }
        if (changed) _userChanges.tryEmit(SettingChange(Keys.SCHEDULED_CLEANUP.name, "${ruleKey(ruleId)}:${onOff(enabled)}"))
    }

    /** 后台自动扫描，每 6 小时一次增量 */
    val autoScan: Flow<Boolean> = prefsData.map { it[Keys.AUTO_SCAN] ?: true }

    suspend fun setAutoScan(enabled: Boolean) = setByUser(Keys.AUTO_SCAN, enabled, onOff(enabled))

    /** 上次自动扫描的结果，没跑过为 null */
    val autoScanLast: Flow<String?> = prefsData.map { it[Keys.AUTO_SCAN_LAST] }

    suspend fun setAutoScanLast(text: String) {
        ds.edit { it[Keys.AUTO_SCAN_LAST] = text }
    }

    /** 上次定时清理的结果，没跑过为 null */
    val scheduledCleanupLast: Flow<String?> = prefsData.map { it[Keys.SCHEDULED_CLEANUP_LAST] }

    suspend fun setScheduledCleanupLast(text: String) {
        ds.edit { it[Keys.SCHEDULED_CLEANUP_LAST] = text }
    }

    /** 压缩后的长边上限（像素），0 为不缩小 */
    val compressMaxSide: Flow<Int> = prefsData.map { it[Keys.COMPRESS_MAX_SIDE] ?: DEFAULT_COMPRESS_MAX_SIDE }

    suspend fun setCompressMaxSide(side: Int) = setByUser(Keys.COMPRESS_MAX_SIDE, side.coerceAtLeast(0))

    /** 压缩时把原图留在回收站，到期自动删除 */
    val compressKeepOriginal: Flow<Boolean> = prefsData.map { it[Keys.COMPRESS_KEEP_ORIGINAL] ?: true }

    suspend fun setCompressKeepOriginal(keep: Boolean) = setByUser(Keys.COMPRESS_KEEP_ORIGINAL, keep, onOff(keep))

    /** JPEG 质量（百分比） */
    val compressQuality: Flow<Int> = prefsData.map { prefs ->
        prefs[Keys.COMPRESS_QUALITY]?.takeIf { it in MIN_COMPRESS_QUALITY..MAX_COMPRESS_QUALITY } ?: DEFAULT_COMPRESS_QUALITY
    }

    suspend fun setCompressQuality(quality: Int) =
        setByUser(Keys.COMPRESS_QUALITY, quality.coerceIn(MIN_COMPRESS_QUALITY, MAX_COMPRESS_QUALITY))

    /** 先给用户对比压缩结果，确认后才替换原图；关闭则直接替换 */
    val compressCompare: Flow<Boolean> = prefsData.map { it[Keys.COMPRESS_COMPARE] ?: true }

    suspend fun setCompressCompare(enabled: Boolean) = setByUser(Keys.COMPRESS_COMPARE, enabled, onOff(enabled))

    // ---- 图库 ----

    /** 每行图片数，与捏合缩放共用 */
    val galleryColumns: Flow<Int> = prefsData.map {
        (it[Keys.GALLERY_COLUMNS] ?: DEFAULT_GALLERY_COLUMNS)
            .coerceIn(MIN_GALLERY_COLUMNS, MAX_GALLERY_COLUMNS)
    }

    suspend fun setGalleryColumns(columns: Int) =
        setByUser(Keys.GALLERY_COLUMNS, columns.coerceIn(MIN_GALLERY_COLUMNS, MAX_GALLERY_COLUMNS))

    val gallerySort: Flow<GallerySort> = prefsData.map { GallerySort.fromName(it[Keys.GALLERY_SORT]) }

    suspend fun setGallerySort(sort: GallerySort) = setByUser(Keys.GALLERY_SORT, sort.name, sort.name.lowercase())

    val archiveSort: Flow<SourceSort> = prefsData.map { SourceSort.fromName(it[Keys.ARCHIVE_SORT]) }

    suspend fun setArchiveSort(sort: SourceSort) = setByUser(Keys.ARCHIVE_SORT, sort.name, sort.name.lowercase())

    val qqSourceSort: Flow<SourceSort> = prefsData.map { SourceSort.fromName(it[Keys.QQ_SOURCE_SORT]) }

    suspend fun setQqSourceSort(sort: SourceSort) = setByUser(Keys.QQ_SOURCE_SORT, sort.name, sort.name.lowercase())

    val cleanupRuleSort: Flow<SourceSort> = prefsData.map { SourceSort.fromName(it[Keys.CLEANUP_RULE_SORT]) }

    suspend fun setCleanupRuleSort(sort: SourceSort) = setByUser(Keys.CLEANUP_RULE_SORT, sort.name, sort.name.lowercase())

    val recycleBinSort: Flow<SourceSort> = prefsData.map { SourceSort.fromName(it[Keys.RECYCLE_BIN_SORT]) }

    suspend fun setRecycleBinSort(sort: SourceSort) = setByUser(Keys.RECYCLE_BIN_SORT, sort.name, sort.name.lowercase())

    val videoSort: Flow<SourceSort> = prefsData.map { SourceSort.fromName(it[Keys.VIDEO_SORT]) }

    suspend fun setVideoSort(sort: SourceSort) = setByUser(Keys.VIDEO_SORT, sort.name, sort.name.lowercase())

    /** 视频页包含收到的文件（QQfile_recv），默认只看聊天视频 */
    val videoIncludeFiles: Flow<Boolean> = prefsData.map { it[Keys.VIDEO_INCLUDE_FILES] ?: false }

    suspend fun setVideoIncludeFiles(include: Boolean) = setByUser(Keys.VIDEO_INCLUDE_FILES, include, onOff(include))

    val qqSourceFacetOrder: Flow<SourceFacetOrder> = prefsData.map { SourceFacetOrder.fromName(it[Keys.QQ_SOURCE_FACET_ORDER]) }

    suspend fun setQqSourceFacetOrder(order: SourceFacetOrder) =
        setByUser(Keys.QQ_SOURCE_FACET_ORDER, order.name, order.name.lowercase())

    /** 超过这个大小的图片在右上角显示大小标记 */
    val galleryLargeThresholdBytes: Flow<Long> = prefsData.map {
        it[Keys.GALLERY_LARGE_BYTES] ?: DEFAULT_LARGE_THRESHOLD_BYTES
    }

    suspend fun setGalleryLargeThresholdBytes(bytes: Long) =
        setByUser(Keys.GALLERY_LARGE_BYTES, bytes.coerceAtLeast(MIN_LARGE_THRESHOLD_BYTES))

    /** 同一张 QQ 图片的多个版本只显示最大的那张，默认开启 */
    val galleryStackVariants: Flow<Boolean> = prefsData.map { it[Keys.GALLERY_STACK_VARIANTS] ?: true }

    suspend fun setGalleryStackVariants(enabled: Boolean) = setByUser(Keys.GALLERY_STACK_VARIANTS, enabled, onOff(enabled))

    /** 图片网格右侧的快速滚动条，默认开启 */
    val fastScrollEnabled: Flow<Boolean> = prefsData.map { it[Keys.FAST_SCROLL] ?: true }

    suspend fun setFastScrollEnabled(enabled: Boolean) = setByUser(Keys.FAST_SCROLL, enabled, onOff(enabled))

    /** 归档的图片也在图库等处显示，默认只在归档页 */
    val archiveVisible: Flow<Boolean> = prefsData.map { it[Keys.ARCHIVE_VISIBLE] ?: false }.distinctUntilChanged()

    suspend fun setArchiveVisible(visible: Boolean) = setByUser(Keys.ARCHIVE_VISIBLE, visible, onOff(visible))

    // ---- 外观 ----

    val themeSettings: Flow<ThemeSettings> = prefsData.map { prefs ->
        ThemeSettings(
            mode = prefs[Keys.THEME_MODE]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: ThemeMode.SYSTEM,
            dynamicColor = prefs[Keys.DYNAMIC_COLOR] ?: true,
            seedColor = prefs[Keys.SEED_COLOR] ?: ThemeSettings.DEFAULT_SEED_COLOR,
            style = prefs[Keys.PALETTE_STYLE]?.let { runCatching { PaletteStyle.valueOf(it) }.getOrNull() } ?: PaletteStyle.VIBRANT,
            pureBlack = prefs[Keys.PURE_BLACK] ?: false,
        )
    }.distinctUntilChanged()

    suspend fun setThemeMode(mode: ThemeMode) = setByUser(Keys.THEME_MODE, mode.name, mode.name.lowercase())

    suspend fun setDynamicColorEnabled(enabled: Boolean) = setByUser(Keys.DYNAMIC_COLOR, enabled, onOff(enabled))

    suspend fun setSeedColor(color: Int) = setByUser(Keys.SEED_COLOR, color, "#%06X".format(color and 0xFFFFFF))

    suspend fun setPaletteStyle(style: PaletteStyle) = setByUser(Keys.PALETTE_STYLE, style.name, style.name.lowercase())

    suspend fun setPureBlack(enabled: Boolean) = setByUser(Keys.PURE_BLACK, enabled, onOff(enabled))

    // ---- 首次引导 ----

    val onboardingDone: Flow<Boolean> = prefsData.map { it[Keys.ONBOARDING_DONE] ?: false }

    suspend fun setOnboardingDone(done: Boolean) {
        ds.edit { it[Keys.ONBOARDING_DONE] = done }
    }

    // ---- 通知权限（Android 13 起）：第一次有后台任务时询问一次 ----

    val notificationPermissionAsked: Flow<Boolean> = prefsData.map { it[Keys.NOTIFICATION_ASKED] ?: false }

    suspend fun setNotificationPermissionAsked() {
        ds.edit { it[Keys.NOTIFICATION_ASKED] = true }
    }

    // ---- 看图转场：true 为缩略图共享元素，false 为缩放进入 ----

    val detailSharedTransition: Flow<Boolean> = prefsData.map { it[Keys.DETAIL_SHARED_TRANSITION] ?: true }

    suspend fun setDetailSharedTransition(enabled: Boolean) = setByUser(Keys.DETAIL_SHARED_TRANSITION, enabled, onOff(enabled))

    // ---- 高级功能（见 ChatFeatures）：只能在 Root 方式下开启 ----

    val advancedFeatures: Flow<Boolean> = prefsData.map { it[Keys.ADVANCED_FEATURES] ?: false }

    suspend fun setAdvancedFeatures(enabled: Boolean) = setByUser(Keys.ADVANCED_FEATURES, enabled, onOff(enabled))

    /** 看过风险提示，再次开启时不再显示 */
    val advancedRiskAcknowledged: Flow<Boolean> = prefsData.map { it[Keys.ADVANCED_RISK_ACK] ?: false }

    suspend fun enableAdvancedFeatures() {
        var changed = false
        ds.edit {
            changed = it[Keys.ADVANCED_FEATURES] != true
            it[Keys.ADVANCED_RISK_ACK] = true
            it[Keys.ADVANCED_FEATURES] = true
        }
        if (changed) _userChanges.tryEmit(SettingChange(Keys.ADVANCED_FEATURES.name, onOff(true)))
    }

    // ---- 演示模式（见 DemoMode） ----

    val demoMode: Flow<Boolean> = prefsData.map { it[Keys.DEMO_MODE] ?: false }

    suspend fun setDemoMode(enabled: Boolean) = setByUser(Keys.DEMO_MODE, enabled, onOff(enabled))

    // ---- 日志 ----

    /** 日志里原样记录 uid 与 QQ 数据库路径，默认关闭（见 LogRedactor） */
    val detailedLog: Flow<Boolean> = prefsData.map { it[Keys.DETAILED_LOG] ?: false }

    suspend fun setDetailedLog(enabled: Boolean) = setByUser(Keys.DETAILED_LOG, enabled, onOff(enabled))

    // ---- 用户协议与统计（见 Analytics） ----

    /** 同意过的协议版本，0 为没同意过；协议更新后要重新同意，之前不收集任何统计 */
    val agreementVersion: Flow<Int> = prefsData.map { it[Keys.AGREEMENT_VERSION] ?: 0 }

    suspend fun setAgreementVersion(version: Int) {
        ds.edit { it[Keys.AGREEMENT_VERSION] = version }
    }

    /** 匿名统计，默认开启；关掉后只统计活跃用户 */
    val usageAnalytics: Flow<Boolean> = prefsData.map { it[Keys.USAGE_ANALYTICS] ?: true }

    suspend fun setUsageAnalytics(enabled: Boolean) {
        ds.edit { it[Keys.USAGE_ANALYTICS] = enabled }
    }

    /** 自动上传崩溃日志，默认开启 */
    val crashReports: Flow<Boolean> = prefsData.map { it[Keys.CRASH_REPORTS] ?: true }

    suspend fun setCrashReports(enabled: Boolean) = setByUser(Keys.CRASH_REPORTS, enabled, onOff(enabled))

    // ---- 保存到相册 ----

    /** 保存后移入回收站，记住上次的选择 */
    val saveThenTrash: Flow<Boolean> = prefsData.map { it[Keys.SAVE_THEN_TRASH] ?: true }

    fun setSaveThenTrash(enabled: Boolean) {
        appScope.launch { setByUser(Keys.SAVE_THEN_TRASH, enabled, onOff(enabled)) }
    }

    val exportSubdirs: Flow<List<String>> = prefsData.map { decodeSubdirs(it[Keys.EXPORT_SUBDIRS]) }

    /** 在应用范围里保存，页面关掉也不会丢 */
    fun addExportSubdir(name: String) {
        val clean = sanitizeExportSubdir(name) ?: return
        appScope.launch {
            ds.edit { prefs ->
                val current = decodeSubdirs(prefs[Keys.EXPORT_SUBDIRS])
                if (current.none { it.equals(clean, ignoreCase = true) }) {
                    prefs[Keys.EXPORT_SUBDIRS] = cleanupJson.encodeToString(current + clean)
                }
            }
            _userChanges.tryEmit(SettingChange(Keys.EXPORT_SUBDIRS.name, "add"))
        }
    }

    fun removeExportSubdir(name: String) {
        appScope.launch {
            ds.edit { prefs ->
                val current = decodeSubdirs(prefs[Keys.EXPORT_SUBDIRS])
                prefs[Keys.EXPORT_SUBDIRS] = cleanupJson.encodeToString(current.filterNot { it == name })
            }
            _userChanges.tryEmit(SettingChange(Keys.EXPORT_SUBDIRS.name, "remove"))
        }
    }

    private fun decodeSubdirs(raw: String?): List<String> =
        raw?.let { runCatching { cleanupJson.decodeFromString<List<String>>(it) }.getOrNull() } ?: emptyList()

    companion object {
        const val DEFAULT_CHATPIC_PATH =
            "/storage/emulated/0/Android/data/com.tencent.mobileqq/Tencent/MobileQQ/chatpic"

        const val DEFAULT_COMPRESS_MAX_SIDE = 2560

        const val DEFAULT_COMPRESS_QUALITY = 80
        const val MIN_COMPRESS_QUALITY = 30
        const val MAX_COMPRESS_QUALITY = 95

        /** 可选的压缩质量 */
        val COMPRESS_QUALITY_OPTIONS = listOf(90, 80, 70, 60, 50)

        const val DEFAULT_GALLERY_COLUMNS = 4
        const val MIN_GALLERY_COLUMNS = 2
        const val MAX_GALLERY_COLUMNS = 6

        const val DEFAULT_LARGE_THRESHOLD_BYTES = 1L * 1024 * 1024
        const val MIN_LARGE_THRESHOLD_BYTES = 100L * 1024

        /** 去掉文件系统不允许的字符并限制长度；无效时返回 null */
        fun sanitizeExportSubdir(name: String): String? {
            val cleaned = name.trim().replace(Regex("""[/\\:*?"<>|]"""), "").trim()
            return cleaned.ifBlank { null }?.take(40)
        }
    }

    private object Keys {
        val ACCESS_MODE = stringPreferencesKey("access_mode")
        val CHATPIC_PATH = stringPreferencesKey("chatpic_path")
        val QQ_SOURCES_COMPLETE = booleanPreferencesKey("qq_sources_complete")
        val QQ_SOURCES_PROBLEM = stringPreferencesKey("qq_sources_problem")
        val QQ_READ_BASELINE = stringPreferencesKey("qq_read_baseline")
        val QQ_AUTO_REFRESH = booleanPreferencesKey("qq_auto_refresh")
        val QQ_PARSE_VERSION = intPreferencesKey("qq_parse_version")

        val QUARANTINE_DAYS = intPreferencesKey("quarantine_days")
        val COMPRESS_MAX_SIDE = intPreferencesKey("compress_max_side")
        val COMPRESS_KEEP_ORIGINAL = booleanPreferencesKey("compress_keep_original")
        val COMPRESS_QUALITY = intPreferencesKey("compress_quality")
        val COMPRESS_COMPARE = booleanPreferencesKey("compress_compare")

        val GALLERY_COLUMNS = intPreferencesKey("gallery_columns")
        val GALLERY_SORT = stringPreferencesKey("gallery_sort")
        val ARCHIVE_SORT = stringPreferencesKey("archive_sort")
        val GALLERY_LARGE_BYTES = longPreferencesKey("gallery_large_bytes")
        val GALLERY_STACK_VARIANTS = booleanPreferencesKey("gallery_stack_variants")
        val FAST_SCROLL = booleanPreferencesKey("fast_scroll")
        val ARCHIVE_VISIBLE = booleanPreferencesKey("archive_visible")
        val QQ_SOURCE_SORT = stringPreferencesKey("qq_source_sort")
        val CLEANUP_RULE_SORT = stringPreferencesKey("cleanup_rule_sort")
        val RECYCLE_BIN_SORT = stringPreferencesKey("recycle_bin_sort")
        val VIDEO_SORT = stringPreferencesKey("video_sort")
        val VIDEO_INCLUDE_FILES = booleanPreferencesKey("video_include_files")
        val SCHEDULED_CLEANUP = stringSetPreferencesKey("scheduled_cleanup_rules")
        val SCHEDULED_CLEANUP_LAST = stringPreferencesKey("scheduled_cleanup_last")
        val AUTO_SCAN = booleanPreferencesKey("auto_scan")
        val AUTO_SCAN_LAST = stringPreferencesKey("auto_scan_last")
        val QQ_SOURCE_FACET_ORDER = stringPreferencesKey("qq_source_facet_order")

        val THEME_MODE = stringPreferencesKey("theme_mode")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val SEED_COLOR = intPreferencesKey("seed_color")
        val PALETTE_STYLE = stringPreferencesKey("palette_style")
        val PURE_BLACK = booleanPreferencesKey("pure_black")
        val ONBOARDING_DONE = booleanPreferencesKey("onboarding_done")
        val NOTIFICATION_ASKED = booleanPreferencesKey("notification_permission_asked")
        val DETAIL_SHARED_TRANSITION = booleanPreferencesKey("detail_shared_transition")
        val DEMO_MODE = booleanPreferencesKey("demo_mode")
        val ADVANCED_FEATURES = booleanPreferencesKey("advanced_features")
        val ADVANCED_RISK_ACK = booleanPreferencesKey("advanced_risk_ack")
        val AGREEMENT_VERSION = intPreferencesKey("agreement_version")
        val USAGE_ANALYTICS = booleanPreferencesKey("usage_analytics")
        val CRASH_REPORTS = booleanPreferencesKey("crash_reports")
        val DETAILED_LOG = booleanPreferencesKey("detailed_log")
        val EXPORT_SUBDIRS = stringPreferencesKey("export_subdirs")
        val SAVE_THEN_TRASH = booleanPreferencesKey("save_then_trash")
    }
}

/** 界面上改的一项设置：[key] 键名，[value] 新值，见 [SettingsRepository.userChanges] */
data class SettingChange(val key: String, val value: String?)
