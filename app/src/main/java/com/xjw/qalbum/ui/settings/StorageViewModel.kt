package com.xjw.qalbum.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xjw.qalbum.service.storage.StorageMaintenance
import kotlinx.coroutines.launch

/** 存储空间页，操作见 [StorageMaintenance] */
class StorageViewModel(private val maintenance: StorageMaintenance) : ViewModel() {
    val usage = maintenance.usage
    val progress = maintenance.progress
    val message = maintenance.message

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch { runCatching { maintenance.refresh() } }
    }

    fun slim() = maintenance.slim()
    fun clearCache() = maintenance.clearCache()
    fun clearLogs() = maintenance.clearLogs()
    fun acknowledgeMessage() = maintenance.acknowledgeMessage()
}
