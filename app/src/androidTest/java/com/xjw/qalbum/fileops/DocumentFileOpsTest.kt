package com.xjw.qalbum.fileops

import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xjw.qalbum.TestDatabase
import com.xjw.qalbum.TestSettings
import com.xjw.qalbum.appContext
import com.xjw.qalbum.data.db.dao.ImageDao
import com.xjw.qalbum.domain.model.AccessMode
import com.xjw.qalbum.domain.model.ScanProgress
import com.xjw.qalbum.familyPaths
import com.xjw.qalbum.md5
import com.xjw.qalbum.service.cleanup.ArchiveManager
import com.xjw.qalbum.service.cleanup.LinkedPictureOperations.RestoreOutcome
import com.xjw.qalbum.service.cleanup.PictureDeleteOptions
import com.xjw.qalbum.service.cleanup.PictureDeleteResult
import com.xjw.qalbum.service.cleanup.PictureFamilyPlanner
import com.xjw.qalbum.service.cleanup.QuarantineManager
import com.xjw.qalbum.service.indexer.ScanMode
import com.xjw.qalbum.service.indexer.ScanPipeline
import com.xjw.qalbum.service.indexer.transport.AidlScanTransport
import com.xjw.qalbum.solidJpeg
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.io.IOException

/** 直接访问在 Android 11 起的文件操作，系统的文档接口由普通文件模拟 */
@RunWith(AndroidJUnit4::class)
class DocumentFileOpsTest {
    @get:Rule val database = TestDatabase()
    @get:Rule val testSettings = TestSettings()
    private val db get() = database.db
    private val base = File(appContext.filesDir, "document-ops-test")
    private val root = File(base, "chatpic")
    private val trash = File(appContext.getExternalFilesDir(null), "quarantine")
    private val documents = DocumentFileOps(FileDocumentTree(root))
    private val mtime = 1_700_000_000_000L

    @Before
    fun setUp() {
        base.deleteRecursively()
        trash.deleteRecursively()
        root.mkdirs()
    }

    @After
    fun tearDown() {
        base.deleteRecursively()
        trash.deleteRecursively()
    }

    private fun write(relative: String, bytes: ByteArray): File =
        File(root, relative).apply { parentFile!!.mkdirs(); writeBytes(bytes); setLastModified(mtime) }

    private fun content(bytes: ByteArray): ParcelFileDescriptor =
        ParcelFileDescriptor.open(File(base, "content").apply { writeBytes(bytes) }, ParcelFileDescriptor.MODE_READ_ONLY)

    private fun stamp(file: File) = documents.statFiles(arrayOf(file.path)).single().split('|')[3]

    @Test
    fun readsTheSameAsByPath() = runBlocking {
        val picture = write("chatimg/abc/Cache_a", solidJpeg(120, 90))
        write("chatimg/abc/Cache_b", ByteArray(20))
        write("chatimg/def/sub/deeper", ByteArray(3000))
        write("chatimg/.hidden/file", ByteArray(5))
        val byPath = InProcessFileOps()
        fun same(name: String, read: (IFileOps) -> Any) = assertEquals(name, read(byPath), read(documents))

        val dirs = listOf("chatimg/abc", "chatimg/def", "chatimg/none").map { "${root.path}/$it" }
        val transports = listOf(byPath, documents).map { AidlScanTransport(BoundFileOps(it) {}, AccessMode.DIRECT) }
        val (one, two) = transports.map { scan -> scan.listSubdirs("${root.path}/chatimg").toSet() to scan.listFiles(dirs).map { it.dir to it.files?.toSet() } }
        assertEquals(one, two)
        val paths = arrayOf(picture.path, dirs[0], "${root.path}/none")
        same("probe") { it.probeImages(paths).toList() }
        same("headers") { it.readHeaders(paths, 32).toList() }
        // 状态里只有核对用的标记不同
        same("state") { ops -> ops.statFiles(paths).map { it.split('|').take(3) } }
        same("find") { ops -> ops.findFiles(arrayOf(dirs[0], dirs[0]), arrayOf("Cache_a", "Cache")).map { it.split('|').take(4) }.toSet() }
        same("walk") { it.walkFiles(root.path, 0, 10).toList() }
        same("pages") { ops -> listOf(0, 1).map { ops.walkFiles(root.path, it, 1).toList() } }
        same("size") { it.pathStats(paths).toList() }
        same("largest") { it.largestChildren("${root.path}/chatimg", 2).toList() }
    }

    @Test
    fun unreadableFoldersAreNotTakenForEmpty() = runBlocking {
        val locked = write("chatimg/abc/Cache_a", ByteArray(10)).parentFile!!
        Os.chmod(locked.path, 0)
        try {
            val transport = AidlScanTransport(BoundFileOps(documents) {}, AccessMode.DIRECT)
            assertEquals(listOf(null, emptyList<Any>()), transport.listFiles(listOf(locked.path, "${root.path}/none")).map { it.files })
            assertEquals(listOf("0||E"), documents.findFiles(arrayOf(locked.path), arrayOf("")).toList())
            assertEquals(FileOpsImpl.PATH_DENIED, documents.pathStats(arrayOf(locked.path))[0])
        } finally {
            Os.chmod(locked.path, 0x1C0)
        }
    }

    @Test
    fun writingBackCreatesFoldersButNeverOverwrites() {
        val target = File(root, "chatraw/xyz/Cache_new")
        assertEquals(FileOpsImpl.REPLACE_OK, documents.writeFileChecked(target.path, content(ByteArray(500) { 7 }), mtime))
        assertEquals(500, target.length())
        assertEquals(FileOpsImpl.REPLACE_CHANGED, documents.writeFileChecked(target.path, content(ByteArray(9)), mtime))
        assertEquals(500, target.length())
        assertEquals(listOf(target.name), target.parentFile!!.list()!!.toList())
    }

    @Test
    fun aFailedWriteLeavesNothingBehind() {
        val original = write("chatraw/xyz/Cache_old", ByteArray(100))
        // 写不进去的设备，与存储已满时一样
        val full = DocumentFileOps(object : FileDocumentTree(root) {
            override fun open(path: String, write: Boolean) =
                if (write) ParcelFileDescriptor.open(File("/dev/full"), ParcelFileDescriptor.MODE_WRITE_ONLY) else super.open(path, write)
        })
        val backup = File(base, "backup/1.jpg")
        assertEquals(FileOpsImpl.REPLACE_IO, full.writeFileChecked("${original.path}2", content(ByteArray(50)), mtime))
        assertEquals(FileOpsImpl.REPLACE_IO, full.replaceFileChecked(original.path, content(ByteArray(50)), backup.path, stamp(original), mtime))
        assertEquals(listOf(original.name), original.parentFile!!.list()!!.toList())
        assertEquals(100, original.length())
        assertFalse(backup.exists())
    }

    @Test
    fun replacingAndPuttingBackKeepACompleteCopyAtEveryStep() {
        val old = ByteArray(300) { 1 }
        val new = ByteArray(80) { 2 }
        val file = write("chatraw/xyz/Cache_a", old)
        val backup = File(base, "backup/1.jpg")
        assertEquals(FileOpsImpl.REPLACE_CHANGED, documents.replaceFileChecked(file.path, content(new), backup.path, "other", mtime))
        assertFalse(backup.exists())
        assertEquals(FileOpsImpl.REPLACE_OK, documents.replaceFileChecked(file.path, content(new), backup.path, stamp(file), mtime))
        assertArrayEquals(new, file.readBytes())
        assertArrayEquals(old, backup.readBytes())
        assertEquals(FileOpsImpl.REPLACE_OK, documents.restoreFileChecked(backup.path, file.path, stamp(file), mtime))
        assertArrayEquals(old, file.readBytes())
        assertFalse(backup.exists())

        // 旧文件删掉后改名失败：新内容完整地留在旁边，由启动对账接着改名
        var broken = true
        val interrupted = DocumentFileOps(object : FileDocumentTree(root) {
            override fun rename(path: String, name: String) = if (broken) throw IOException("stopped") else super.rename(path, name)
        })
        assertTrue(runCatching { interrupted.replaceFileChecked(file.path, content(new), backup.path, stamp(file), mtime) }.isFailure)
        val temp = File(file.path + FileOpsImpl.TEMP_SUFFIX)
        assertArrayEquals(new, temp.readBytes())
        assertArrayEquals(old, backup.readBytes())
        broken = false
        assertTrue(interrupted.moveFilesChecked(arrayOf(temp.path), arrayOf(file.path), arrayOf(stamp(temp))).single())
        assertArrayEquals(new, file.readBytes())
    }

    /** 送回的文件时间是当时，仍算同一张图：日期不变，之后还能删除 */
    @Test
    fun restoredPicturesKeepTheirDate() = runBlocking {
        val paths = (1..12).flatMap { familyPaths(md5(it), root.path) }
        paths.forEachIndexed { i, path -> write(path.removePrefix(root.path + "/"), solidJpeg(40 + i, 30)) }
        val files = BoundFileOps(documents) {}
        suspend fun scan() = ScanPipeline(db, db.imageDao(), db.dirSnapshotDao(), openTransport = { AidlScanTransport(files, AccessMode.DIRECT) })
            .scan(root.path, ScanMode.FULL).last()
        fun rows() = db.imageDao().listScanRowsInPathRange("${root.path}/", "${root.path}0").associateBy(ImageDao.ScanRow::path)
        assertEquals(ScanProgress.Done(paths.size), scan())

        val koin = GlobalContext.get()
        val settings = testSettings.repository
        val manager = QuarantineManager(
            appContext, koin.get(), db, db.imageDao(), db.cleanupDao(), settings, koin.get(), ArchiveManager(db, settings, testSettings.scope),
        )
        val operations = manager.linkedOperations(files)
        val selected = rows().values.filter { "/chatraw/" in it.path }.map { it.id }
        suspend fun moveToTrash(): PictureDeleteResult {
            var result = PictureDeleteResult()
            PictureFamilyPlanner(db, root.path).batches(selected, PictureDeleteOptions(), files) { result += operations.quarantineAll(it, "测试", Long.MAX_VALUE) }
            return result
        }
        assertEquals(12 to paths.size, moveToTrash().let { it.pictures to it.files })
        assertTrue(paths.none { File(it).exists() })

        val groups = db.cleanupDao().listQuarantinePaged(0, 100).map { db.cleanupDao().getQuarantineGroup(it.groupId!!) }
        assertEquals(setOf(RestoreOutcome.RESTORED), operations.restoreGroups(groups).map { it.outcome }.toSet())
        assertTrue(paths.all { File(it).lastModified() > mtime })
        assertEquals(ScanProgress.Done(0), scan())
        assertEquals(setOf(mtime), rows().values.map { it.mtime }.toSet())
        assertEquals(12, moveToTrash().pictures)
        assertNull(rows().values.find { it.status == "missing" })
    }
}
