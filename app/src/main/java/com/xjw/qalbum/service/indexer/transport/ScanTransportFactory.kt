package com.xjw.qalbum.service.indexer.transport

import com.xjw.qalbum.access.AccessManager
import com.xjw.qalbum.domain.model.AccessMode
import com.xjw.qalbum.fileops.FileOpsClient
import timber.log.Timber

/** 按访问方式创建扫描通道：优先 AIDL，绑定失败时用 shell；文件访问没就绪时为 null */
class ScanTransportFactory(
    private val accessManager: AccessManager,
    private val fileOpsClient: FileOpsClient,
) {

    suspend fun create(): ScanTransport? {
        val provider = accessManager.current()
        if (!provider.isAvailable()) return null
        val mode = provider.getAccessMode()

        fileOpsClient.bind(mode)?.let { bound ->
            Timber.i("ScanTransportFactory: AIDL transport ready ($mode)")
            return AidlScanTransport(bound, mode)
        }

        Timber.w("ScanTransportFactory: AIDL bind failed, fallback to shell transport ($mode)")
        val shell = when (mode) {
            AccessMode.ROOT -> RootStreamingShell()
            AccessMode.SHIZUKU -> ShizukuStreamingShell()
            AccessMode.DIRECT -> return null
        }
        // 要整批读取文件头，不能逐个文件启动进程
        return ShellScanTransport(mode, shell, provider::readHeaders)
    }
}
