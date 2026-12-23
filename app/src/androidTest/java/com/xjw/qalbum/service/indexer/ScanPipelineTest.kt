package com.xjw.qalbum.service.indexer

import android.os.DeadObjectException
import android.system.Os
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xjw.qalbum.TestDatabase
import com.xjw.qalbum.appContext
import com.xjw.qalbum.domain.model.AccessMode
import com.xjw.qalbum.domain.model.ScanProgress
import com.xjw.qalbum.fileops.inProcessFiles
import com.xjw.qalbum.exec
import com.xjw.qalbum.int
import com.xjw.qalbum.long
import com.xjw.qalbum.service.indexer.transport.AidlScanTransport
import com.xjw.qalbum.service.indexer.transport.DirStat
import com.xjw.qalbum.service.indexer.transport.ImageProbe
import com.xjw.qalbum.service.indexer.transport.ScanTransport
import com.xjw.qalbum.solidJpeg
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import timber.log.Timber
import java.io.File

/** 扫描：读不了的目录跳过，连接断开时重连，取消不算失败 */
@RunWith(AndroidJUnit4::class)
class ScanPipelineTest {
    @get:Rule val database = TestDatabase()
    private val db get() = database.db

    /** 放在内部存储，chmod 才有效 */
    private val base = File(appContext.filesDir, "scan-pipeline-test")
    private val root = File(base, "chatpic")
    private val denied = mutableListOf<File>()
    private var opened = 0

    @Before
    fun setUp() {
        base.deleteRecursively()
        root.mkdirs()
    }

    @After
    fun tearDown() {
        allowAll()
        base.deleteRecursively()
    }

    private fun picture(relative: String): File =
        File(root, relative).apply { parentFile!!.mkdirs(); writeBytes(solidJpeg(8, 8)) }

    /** 像 Shizuku 那样读不了这个目录 */
    private fun deny(relative: String) {
        val dir = File(root, relative)
        Os.chmod(dir.path, 0)
        denied += dir
    }

    private fun allowAll() {
        denied.forEach { Os.chmod(it.path, 0x1C0) }
        denied.clear()
    }

    private fun pipeline(open: () -> ScanTransport = ::aidl) =
        ScanPipeline(db, db.imageDao(), db.dirSnapshotDao(), openTransport = { opened++; open() })

    private fun aidl(): ScanTransport = AidlScanTransport(inProcessFiles(), AccessMode.SHIZUKU)

    private fun scan(pipeline: ScanPipeline = pipeline(), root: File = this.root): ScanProgress {
        // 与上一次扫描不能在同一毫秒
        Thread.sleep(2)
        return runBlocking { pipeline.scan(root.path, ScanMode.FULL).last() }
    }

    private fun active(file: File): Int = db.int("SELECT COUNT(*) FROM images WHERE path = ? AND status = 'active'", file.path)

    @Test
    fun unreadableDirectoriesAreSkippedAndTheirPicturesStayIndexed() {
        val a = picture("chatimg/abc/Cache_a")
        val b = picture("chatimg/def/Cache_b")
        val c = picture("chatraw/xyz/Cache_c")
        assertEquals(ScanProgress.Done(3), scan())

        // 读不了的目录里的图，不能标成已消失
        deny("chatimg/def")
        deny("chatraw")
        val d = picture("chatimg/abc/Cache_d")
        assertEquals(ScanProgress.Done(1, skipped = 2), scan())
        for (file in listOf(a, b, c, d)) assertEquals(file.name, 1, active(file))

        // 能读了就照常扫到新图
        allowAll()
        val e = picture("chatraw/xyz/Cache_e")
        assertEquals(ScanProgress.Done(1), scan())
        for (file in listOf(a, b, c, d, e)) assertEquals(file.name, 1, active(file))
    }

    @Test
    fun scanFailsOnlyWhenNoSourceDirectoryCanBeRead() {
        val a = picture("chatimg/abc/Cache_a")
        picture("chatraw/xyz/Cache_c")
        assertEquals(ScanProgress.Done(2), scan())

        deny("chatimg")
        deny("chatraw")
        val failed = scan() as ScanProgress.Failed
        assertEquals("permission_denied", failed.code)
        // 要用户更换访问方式，不重试
        assertTrue(failed.needsUser)
        assertEquals(1, active(a))
    }

    @Test
    fun changingTheFolderReplacesThePicturesUntilItIsChangedBack() {
        val a = picture("chatimg/abc/Cache_a")
        scan()
        val other = File(base, "other/chatpic")
        val b = File(other, "chatraw/xyz/Cache_b").apply { parentFile!!.mkdirs(); writeBytes(solidJpeg(8, 8)) }
        runBlocking { db.qqSourceDao().setCompleteReadAt(5) }
        scan()
        assertEquals(5L, db.long("SELECT complete_read_at FROM qq_source_cache"))
        scan(root = other)
        assertEquals(listOf(0, 1), listOf(a, b).map(::active))
        // 上次读取的是另一个 QQ 的聊天记录，不能再用来判断
        assertEquals(0L, db.long("SELECT complete_read_at FROM qq_source_cache"))
        scan()
        assertEquals(listOf(1, 0), listOf(a, b).map(::active))
    }

    @Test
    fun aPictureDownloadedAgainIsSeenFromThen() {
        val a = picture("chatimg/abc/Cache_a")
        val b = picture("chatimg/abc/Cache_b")
        scan()
        db.exec("UPDATE images SET first_seen = 1000")
        a.delete()
        scan()
        assertEquals(listOf(0, 1), listOf(a, b).map(::active))
        picture("chatimg/abc/Cache_a").setLastModified(1_700_000_000_000L)
        b.setLastModified(1_700_000_000_000L)
        scan()
        assertEquals(listOf(1, 1), listOf(a, b).map(::active))
        assertEquals(listOf(true, false), listOf(a, b).map { db.long("SELECT first_seen FROM images WHERE path = ?", it.path) > 1000 })
    }

    @Test
    fun aReinstalledQqIsScannedAgain() {
        val old = (0 until 100).map { picture("chatimg/%03x/Cache_$it".format(it)) }
        assertEquals(ScanProgress.Done(100), scan())
        // 重装 QQ：原来的目录全没了，重新下载了几张
        File(root, "chatimg").deleteRecursively()
        val new = (0 until 3).map { picture("chatraw/%03x/Cache_n$it".format(it)) }

        // 有一次没列全，不算消失
        old.forEach { it.parentFile!!.mkdirs() }
        var listed = 0
        val partial = scan(
            pipeline {
                object : ScanTransport by aidl() {
                    override suspend fun listSubdirs(root: String): List<DirStat> =
                        aidl().listSubdirs(root).takeUnless { root.endsWith("chatimg") && listed++ == 0 }.orEmpty()
                }
            },
        )
        assertEquals("vanished", (partial as ScanProgress.Failed).code)
        // 分不出读不了和空目录的通道，一律中止
        File(root, "chatimg").deleteRecursively()
        val blind = scan(pipeline { object : ScanTransport by aidl() { override val reportsUnreadable = false } })
        assertEquals("vanished", (blind as ScanProgress.Failed).code)
        assertEquals(100, old.sumOf(::active))

        // 真的没了：旧图标为不在，新图照常入库
        assertEquals(ScanProgress.Done(3), scan())
        assertEquals(0, old.sumOf(::active))
        assertEquals(3, new.sumOf(::active))
    }

    @Test
    fun emptyFilesDoNotKeepTheirFolderFromBeingRemembered() {
        val a = picture("chatimg/abc/Cache_a")
        File(root, "chatimg/abc/Cache_empty").writeBytes(ByteArray(0))
        assertEquals(ScanProgress.Done(1), scan())
        assertEquals(1, active(a))
        assertEquals(1, db.int("SELECT COUNT(*) FROM dir_snapshots"))
    }

    @Test
    fun aConnectionLostWhileListingDirectoriesIsReopenedOnce() {
        picture("chatimg/abc/Cache_a")
        var first = true
        val result = scan(
            pipeline {
                // 列目录时连接断开
                if (first) DyingTransport(aidl()).also { first = false } else aidl()
            },
        )
        assertEquals(ScanProgress.Done(1), result)
        assertEquals(2, opened)
    }

    @Test
    fun aConnectionLostMidwayIsReopenedAndNothingIsMissed() {
        // 认第二批图时连接断开
        val files = (0 until 600).map { picture("chatimg/%03x/Cache_$it".format(it)) }
        var probes = 0
        val result = scan(
            pipeline {
                val real = aidl()
                object : ScanTransport by real {
                    override suspend fun probe(paths: List<String>): List<ImageProbe?> =
                        if (++probes == 2) throw DeadObjectException() else real.probe(paths)
                }
            },
        )
        assertEquals(ScanProgress.Done(600), result)
        assertEquals(2, opened)
        assertEquals(600, files.sumOf(::active))
        assertEquals(600, db.int("SELECT COUNT(*) FROM dir_snapshots"))
        assertEquals(600, db.int("SELECT COUNT(*) FROM images WHERE width = 8 AND height = 8 AND mime = 'image/jpeg'"))
    }

    @Test
    fun exceptionsAfterTheScanWasCancelledAreNotReportedAsErrors() = runBlocking {
        picture("chatimg/abc/Cache_a")
        val errors = mutableListOf<Throwable>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                // 带异常的 error 日志会作为非致命错误上传
                if (priority >= Log.ERROR && t != null) synchronized(errors) { errors += t }
            }
        }
        Timber.plant(tree)
        try {
            // 取消时进行中的调用可能抛出这两种异常
            for (thrown in listOf(DeadObjectException(), IllegalStateException("closed"))) {
                opened = 0
                val listing = CompletableDeferred<Unit>()
                val stuck = object : ScanTransport by aidl() {
                    override suspend fun listSubdirs(root: String): List<DirStat> {
                        listing.complete(Unit)
                        try {
                            awaitCancellation()
                        } catch (_: CancellationException) {
                            throw thrown
                        }
                    }
                }
                val job = launch(Dispatchers.Default) { pipeline { stuck }.scan(root.path, ScanMode.INCREMENTAL).collect {} }
                withTimeout(10_000) { listing.await() }
                job.cancelAndJoin()
                assertTrue("$thrown: $errors", errors.isEmpty())
                // 取消后不再重连
                assertEquals(thrown.toString(), 1, opened)
            }
        } finally {
            Timber.uproot(tree)
        }
    }

    private class DyingTransport(real: ScanTransport) : ScanTransport by real {
        override suspend fun listSubdirs(root: String): List<DirStat> = throw DeadObjectException()
    }
}
