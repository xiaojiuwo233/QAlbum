package com.xjw.qalbum.service.indexer.transport

import android.os.ParcelFileDescriptor
import com.xjw.qalbum.domain.model.AccessMode
import com.xjw.qalbum.domain.model.FileInfo
import com.xjw.qalbum.fileops.BoundFileOps
import com.xjw.qalbum.fileops.DirListingCodec
import com.xjw.qalbum.fileops.FileOpsImpl
import com.xjw.qalbum.service.indexer.MagicBytesDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.BufferedInputStream
import java.io.DataInputStream

/** 首选的传输：文件操作由特权进程并行完成，每批只有一次跨进程调用 */
class AidlScanTransport(
    private val bound: BoundFileOps,
    mode: AccessMode,
) : ScanTransport {

    override val name: String = "aidl-${mode.name.lowercase()}"

    override suspend fun listSubdirs(root: String): List<DirStat> {
        val listing = list(listOf(root), directories = true).single()
        if (listing.errno != 0) throw DirectoryReadException(root, listing.errno)
        return listing.entries.map { DirStat("$root/${it.name}", it.mtimeMs) }
    }

    override suspend fun listFiles(dirs: List<String>): List<DirListing> = dirs.zip(list(dirs, directories = false)) { dir, listing ->
        DirListing(dir, listing.entries.map { FileInfo("$dir/${it.name}", it.name, it.size, it.mtimeMs) }.takeIf { listing.errno == 0 })
    }

    /** 结果可能超过一次 binder 调用的上限，从管道里边写边读 */
    private suspend fun list(dirs: List<String>, directories: Boolean): List<DirListingCodec.Listing> = coroutineScope {
        val (input, output) = ParcelFileDescriptor.createPipe()
        try {
            val listings = async(Dispatchers.IO) {
                DataInputStream(BufferedInputStream(ParcelFileDescriptor.AutoCloseInputStream(input), BUFFER_BYTES)).use { stream -> dirs.map { DirListingCodec.read(stream) } }
            }
            output.use { out -> bound.callWithTimeout(CALL_TIMEOUT_MS) { it.listDirs(dirs.toTypedArray(), directories, out) } }
            listings.await()
        } catch (t: Throwable) {
            // 让还在等数据的那一头停下
            runCatching { input.close() }
            throw t
        }
    }

    override suspend fun probe(paths: List<String>): List<ImageProbe?> = paths.chunked(PROBE_BATCH).flatMap { page ->
        val found = bound.callWithTimeout(CALL_TIMEOUT_MS) { it.probeImages(page.toTypedArray()) }
        page.indices.map { i ->
            val type = found[i * 3]
            if (type == FileOpsImpl.PROBE_UNREADABLE) null
            else ImageProbe(MagicBytesDetector.ImageType.entries.getOrNull(type), found[i * 3 + 1], found[i * 3 + 2])
        }
    }

    override val readsImageSizes: Boolean get() = true

    override val reportsUnreadable: Boolean get() = true

    override fun close() = bound.close()

    private companion object {
        const val BUFFER_BYTES = 64 * 1024

        /** 一次调用带的路径数（binder 一次最多传 1 MB） */
        const val PROBE_BATCH = 1_000

        /** 慢的存储上一批可能超过默认的 30 秒 */
        const val CALL_TIMEOUT_MS = 60_000L
    }
}
