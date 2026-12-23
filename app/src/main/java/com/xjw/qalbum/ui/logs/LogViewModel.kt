package com.xjw.qalbum.ui.logs

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.log.AppLog
import com.xjw.qalbum.log.LogEntry
import com.xjw.qalbum.log.LogLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class LogUiState(
    val entries: List<LogEntry> = emptyList(),
    val totalCount: Int = 0,
    val minLevel: LogLevel = LogLevel.V,
    val query: String = "",
    val diskSizeBytes: Long = 0L,
)

class LogViewModel(private val settings: SettingsRepository, private val appScope: CoroutineScope) : ViewModel() {

    /** 开启后原样记录 uid 与 QQ 数据库路径等 */
    val detailed: StateFlow<Boolean> = settings.detailedLog.stateIn(viewModelScope, SharingStarted.Eagerly, AppLog.detailed)

    /** 在应用范围里保存，返回后也不会丢 */
    fun setDetailed(enabled: Boolean) {
        appScope.launch { settings.setDetailedLog(enabled) }
    }

    private val minLevel = MutableStateFlow(LogLevel.V)
    private val query = MutableStateFlow("")

    val uiState: StateFlow<LogUiState> = combine(
        // 限制刷新频率，并立即显示一次
        AppLog.version.sample(SAMPLE_MS).onStart { emit(AppLog.version.value) },
        minLevel,
        query,
    ) { _, level, q ->
        val all = AppLog.snapshot()
        val filtered = all.filter { entry ->
            entry.level.priority >= level.priority &&
                (q.isBlank() || entry.tag.contains(q, ignoreCase = true) ||
                    entry.message.contains(q, ignoreCase = true))
        }
        LogUiState(
            entries = filtered,
            totalCount = all.size,
            minLevel = level,
            query = q,
            diskSizeBytes = AppLog.diskSizeBytes(),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LogUiState())

    fun setMinLevel(level: LogLevel) { minLevel.value = level }
    fun setQuery(text: String) { query.value = text }

    /** 导出成可分享的文件，失败时为 null */
    fun export(onResult: (Uri?) -> Unit) {
        viewModelScope.launch {
            val uri = withContext(Dispatchers.IO) { AppLog.exportShareUri() }
            onResult(uri)
        }
    }

    /** 存到「下载/QAlbum」，返回文件名，失败时为 null */
    fun saveToDownloads(onResult: (String?) -> Unit) {
        viewModelScope.launch {
            val name = withContext(Dispatchers.IO) { AppLog.exportToDownloads() }
            onResult(name)
        }
    }

    fun clear() = AppLog.clear()

    private companion object {
        const val SAMPLE_MS = 250L
    }
}
