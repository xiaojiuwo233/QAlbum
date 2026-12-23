package com.xjw.qalbum.ui.dashboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xjw.qalbum.access.ChatFeatures
import com.xjw.qalbum.data.db.dao.CleanupDao
import com.xjw.qalbum.data.db.dao.ImageDao
import com.xjw.qalbum.data.db.dao.OriginalBackupDao
import com.xjw.qalbum.domain.model.ScanProgress
import com.xjw.qalbum.service.indexer.ScanController
import com.xjw.qalbum.data.paging.calmDuringBulkWrites
import com.xjw.qalbum.data.paging.throttle
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import java.util.Calendar

class DashboardViewModel(
    private val images: ImageDao,
    private val scanController: ScanController,
    private val cleanupDao: CleanupDao,
    private val backups: OriginalBackupDao,
    chatFeatures: ChatFeatures,
) : ViewModel() {

    val uiState: StateFlow<DashboardUiState> = combine(
        images.observeSourceBreakdown().calmDuringBulkWrites().throttle(),
        cleanupDao.observeQuarantineStats().calmDuringBulkWrites(),
        images.observeThumbnailTrashSummary().calmDuringBulkWrites(),
    ) { breakdown, quarantine, thumbnailTrash ->
        DashboardUiState(
            loaded = true,
            imageCount = breakdown.sumOf { it.count },
            totalSizeBytes = breakdown.sumOf { it.bytes },
            breakdown = breakdown,
            quarantineCount = quarantine.count,
            quarantineBytes = quarantine.bytes,
            thumbnailTrashCount = thumbnailTrash.count,
            thumbnailTrashBytes = thumbnailTrash.bytes,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = DashboardUiState(),
    )

    val cleanedStats: StateFlow<CleanedStats> =
        combine(images.observeCleanedStats().calmDuringBulkWrites(), backups.observeFreedStats().calmDuringBulkWrites(), ::CleanedStats).stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = CleanedStats(),
        )

    /** 今日已清理。每次重新订阅时重算零点，过了零点回到页面也会更新 */
    val todayCleanedStats: StateFlow<CleanedStats> =
        flow {
            val since = startOfTodayMillis()
            emitAll(
                combine(
                    images.observeCleanedStatsSince(since).calmDuringBulkWrites(), backups.observeFreedStatsSince(since).calmDuringBulkWrites(), ::CleanedStats,
                ),
            )
        }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = CleanedStats(),
            )

    val chatAvailable: StateFlow<Boolean> = chatFeatures.available
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val scanRunning: StateFlow<Boolean> = scanController.running
    val scanProgress: StateFlow<ScanProgress?> = scanController.progress

    val scanAutomatic: StateFlow<Boolean> = scanController.automatic

    fun startScan() = scanController.startIncrementalScan()
    fun startFullScan() = scanController.startFullScan()
    fun cancelScan() = scanController.cancel()

    private fun startOfTodayMillis(): Long =
        Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
}

/** 「已清理」：永久删除的图片，加上压缩省下的空间；原图备份删掉后才计入 */
data class CleanedStats(
    val deleted: ImageDao.CleanedStatsRow = ImageDao.CleanedStatsRow(0, 0L),
    val compressed: ImageDao.CleanedStatsRow = ImageDao.CleanedStatsRow(0, 0L),
) {
    val bytes: Long get() = deleted.bytes + compressed.bytes
    val isEmpty: Boolean get() = deleted.count <= 0 && compressed.count <= 0
}

data class DashboardUiState(
    /** 首批统计是否已到，用来区分没有图片与还没查完 */
    val loaded: Boolean = false,
    val imageCount: Int = 0,
    val totalSizeBytes: Long = 0L,
    val breakdown: List<ImageDao.SourceBreakdownRow> = emptyList(),
    val quarantineCount: Int = 0,
    val quarantineBytes: Long = 0L,
    val thumbnailTrashCount: Int = 0,
    val thumbnailTrashBytes: Long = 0L,
)
