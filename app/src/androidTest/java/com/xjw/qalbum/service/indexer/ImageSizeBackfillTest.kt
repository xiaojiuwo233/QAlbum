package com.xjw.qalbum.service.indexer

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xjw.qalbum.TestDatabase
import com.xjw.qalbum.appContext
import com.xjw.qalbum.fileops.FileOpsImpl
import com.xjw.qalbum.imageRow
import com.xjw.qalbum.service.indexer.transport.DirListing
import com.xjw.qalbum.service.indexer.transport.DirStat
import com.xjw.qalbum.service.indexer.transport.ScanTransport
import com.xjw.qalbum.service.work.BackgroundTasks
import com.xjw.qalbum.solidJpeg
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** 补读宽高（读文件头在本进程内执行） */
@RunWith(AndroidJUnit4::class)
class ImageSizeBackfillTest {
    @get:Rule val database = TestDatabase()
    private val db get() = database.db
    private val root = File(appContext.getExternalFilesDir(null), "size-backfill-test")
    /** 补读跑在这里，等它的子协程结束就是跑完了 */
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var files = 0

    @Before
    fun setUp() {
        root.deleteRecursively()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
        work.cancel()
    }

    @Test
    fun onlyRowsWithoutASizeAreRead() = runBlocking {
        val unread = insert(picture(1200, 900), width = 0, height = 0)
        val gone = insert(File(root, "gone/Cache_1"), width = 0, height = 0)
        val known = insert(picture(2560, 1600), width = 640, height = 400)

        backfill { InProcessSizes }.startIfNeeded()
        awaitIdle()

        assertEquals(1200 to 900, size(unread))
        // 读不到的记 -1，不再反复尝试
        assertEquals(-1 to -1, size(gone))
        assertEquals(640 to 400, size(known))
        // 都有了就不再打开文件服务
        var opened = 0
        backfill { opened++; InProcessSizes }.startIfNeeded()
        awaitIdle()
        assertEquals(0, opened)
    }

    private fun backfill(open: suspend () -> ScanTransport?) = ImageSizeBackfill(
        imageDao = db.imageDao(), openTransport = open, tasks = BackgroundTasks(appContext), appScope = work,
    )

    private suspend fun awaitIdle() = withTimeout(30_000) {
        work.coroutineContext[Job]!!.children.forEach { it.join() }
    }

    private suspend fun size(id: Long): Pair<Int, Int> = db.imageDao().getById(id)!!.let { it.width to it.height }

    /** 写一张纯色 JPEG */
    private fun picture(width: Int, height: Int): File {
        val n = ++files
        return File(root, "chatraw/$n/Cache_$n").apply { parentFile!!.mkdirs(); writeBytes(solidJpeg(width, height)) }
    }

    private suspend fun insert(file: File, width: Int, height: Int, sourceType: String = "chatraw"): Long =
        db.imageDao().insert(imageRow(file.path, sourceType, file.length(), 1_700_000_000_000L, width = width, height = height))

    /** 只会读宽高的传输：在本进程里解析文件头 */
    private object InProcessSizes : ScanTransport {
        override val name = "in-process"
        override suspend fun listSubdirs(root: String): List<DirStat> = emptyList()
        override fun listFiles(dirs: List<String>): Flow<DirListing> = emptyFlow()
        override suspend fun readHeaders(paths: List<String>, n: Int): List<ByteArray?> = paths.map { null }
        override val readsImageSizes = true
        override suspend fun readImageSizes(paths: List<String>): List<Pair<Int, Int>?> {
            val sizes = FileOpsImpl.readImageInfo(paths.toTypedArray())
            return paths.indices.map { i -> (sizes[i * 2] to sizes[i * 2 + 1]).takeIf { it.first > 0 && it.second > 0 } }
        }
        override fun close() {}
    }
}
