package com.xjw.qalbum.service.indexer

import com.xjw.qalbum.data.db.dao.ImageDao
import com.xjw.qalbum.data.paging.BulkWrites
import com.xjw.qalbum.service.indexer.transport.ScanTransport
import com.xjw.qalbum.service.work.BackgroundTasks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import timber.log.Timber

/** 补读宽高：扫描时没读到宽高的图在后台读一次文件头，读不到的记 -1 */
class ImageSizeBackfill(
    private val imageDao: ImageDao,
    /** 文件访问没就绪时为 null */
    private val openTransport: suspend () -> ScanTransport?,
    private val tasks: BackgroundTasks,
    private val appScope: CoroutineScope,
) {
    private var job: Job? = null

    /** 有待补的行时在后台执行，已在执行则忽略 */
    @Synchronized
    fun startIfNeeded() {
        if (job?.isActive == true) return
        job = appScope.launch {
            val pending = imageDao.countMissingSize()
            if (pending == 0) return@launch
            tasks.track("读取图片尺寸") { handle ->
                try {
                    run(pending, handle)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e, "ImageSizeBackfill failed")
                }
            }
        }
    }

    private suspend fun run(pending: Int, handle: BackgroundTasks.Handle) {
        val transport = openTransport() ?: return
        try {
            // shell 读不了宽高，留到有特权服务时再补
            if (!transport.readsImageSizes) return
            BulkWrites.hold { fill(transport, pending) { done -> handle.update("已读取 $done / $pending 张", done.toLong(), pending.toLong()) } }
        } finally {
            transport.close()
        }
    }

    private suspend fun fill(transport: ScanTransport, pending: Int, onProgress: (Int) -> Unit) {
        var afterId = 0L
        var done = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val rows = imageDao.rowsMissingSize(afterId, PAGE)
            if (rows.isEmpty()) break
            afterId = rows.last().id
            val found = transport.probe(rows.map { it.path })
            imageDao.saveSizes(rows.zip(found) { row, image ->
                if (image == null || image.width == 0) ImageDao.SizeWrite(row.id, UNKNOWN, UNKNOWN) else ImageDao.SizeWrite(row.id, image.width, image.height)
            })
            done += rows.size
            onProgress(done.coerceAtMost(pending))
        }
        Timber.i("ImageSizeBackfill: $done rows")
    }

    private companion object {
        const val PAGE = 400

        /** 读不到宽高，不再补读 */
        const val UNKNOWN = -1
    }
}
