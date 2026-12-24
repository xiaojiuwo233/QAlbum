package com.xjw.qalbum.access

import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.domain.model.AccessMode
import kotlinx.coroutines.flow.first

/** 按设置返回对应的文件访问方式 */
class AccessManager(
    private val settingsRepository: SettingsRepository,
    private val shizukuFileAccess: FileAccessProvider,
    private val rootFileAccess: FileAccessProvider,
    val direct: DirectFileAccess,
) {

    suspend fun current(): FileAccessProvider {
        val mode = settingsRepository.accessMode.first()
        return providerOf(mode)
    }

    fun providerOf(mode: AccessMode): FileAccessProvider = when (mode) {
        AccessMode.SHIZUKU -> shizukuFileAccess
        AccessMode.ROOT -> rootFileAccess
        AccessMode.DIRECT -> direct
    }
}
