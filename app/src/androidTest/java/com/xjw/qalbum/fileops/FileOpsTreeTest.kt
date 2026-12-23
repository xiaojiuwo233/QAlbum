package com.xjw.qalbum.fileops

import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xjw.qalbum.appContext
import com.xjw.qalbum.domain.model.AccessMode
import com.xjw.qalbum.domain.model.FileInfo
import com.xjw.qalbum.service.indexer.MagicBytesDetector
import com.xjw.qalbum.service.indexer.transport.AidlScanTransport
import com.xjw.qalbum.service.indexer.transport.DirectoryReadException
import com.xjw.qalbum.solidJpeg
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** 特权进程里给 QQ 缓存页与视频页用的目录操作（在测试进程里直接跑同一份 [FileOpsImpl]） */
@RunWith(AndroidJUnit4::class)
class FileOpsTreeTest {
    private val root = File(appContext.filesDir, "fileops-tree-test")

    @Before
    fun setUp() {
        root.deleteRecursively()
        root.mkdirs()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun write(relative: String, bytes: Int): File =
        File(root, relative).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(bytes)) }

    private val transport = AidlScanTransport(inProcessFiles(), AccessMode.SHIZUKU)

    @Test
    fun missingAndEmptyScanDirectoriesAreEmptyNotUnreadable() = runBlocking {
        val empty = File(root, "empty").apply { mkdirs() }
        for (dir in listOf(empty.path, "${root.path}/missing")) {
            assertTrue(transport.listSubdirs(dir).isEmpty())
            assertEquals(emptyList<FileInfo>(), transport.listFiles(listOf(dir)).single().files)
        }
    }

    @Test
    fun deniedScanDirectoriesReportPermissionInsteadOfLookingEmpty() = runBlocking {
        val denied = write("denied/file", 1).parentFile!!
        val readable = write("readable/file", 3).parentFile!!
        // 0：列不出名字；0400：列得出名字、读不了里面的文件
        for (mode in listOf(0, 0x100)) {
            Os.chmod(denied.path, mode)
            try {
                assertEquals(OsConstants.EACCES, runCatching { transport.listSubdirs(denied.path) }.exceptionOrNull().let { (it as DirectoryReadException).errno })
                // 列文件不抛异常：一个目录读不了，同一批里的别的照常
                val (first, second) = transport.listFiles(listOf(denied.path, readable.path))
                assertEquals(denied.path to null, first.dir to first.files)
                assertEquals(listOf(3L), second.files!!.map { it.size })
            } finally {
                Os.chmod(denied.path, 0x1C0)
            }
        }
    }

    @Test
    fun largeDirectoriesAreListedInFullAndInOrder() = runBlocking {
        // 名单比管道和一次 binder 调用都大
        val names = (1..12_000).map { "Cache_${"%064x".format(it)}" }
        val big = File(root, "big").apply { mkdirs() }
        names.forEach { File(big, it).createNewFile() }
        write("small/a", 5)
        val (first, second) = transport.listFiles(listOf(big.path, "${root.path}/small"))
        assertEquals(names.toSet(), first.files!!.map { it.name }.toSet())
        assertEquals(listOf("${root.path}/small/a" to 5L), second.files!!.map { it.path to it.size })
        assertEquals(setOf("big", "small"), transport.listSubdirs(root.path).map { it.path.substringAfterLast('/') }.toSet())
    }

    @Test
    fun picturesAreRecognisedWithTheirSizeInOneGo() = runBlocking {
        val picture = File(root, "jpeg").apply { writeBytes(solidJpeg(120, 90)) }
        val text = write("text", 100)
        val found = transport.probe(listOf(picture.path, text.path, "${root.path}/missing"))
        assertEquals(listOf(MagicBytesDetector.ImageType.JPEG, 120, 90), found[0]!!.let { listOf(it.type, it.width, it.height) })
        assertNull(found[1]!!.type)
        assertNull(found[2])
    }

    @Test
    fun statsCountFilesRecursivelyWithoutFollowingLinks() {
        write("cache/a", 10)
        write("cache/sub/b", 20)
        write("cache/sub/deeper/c", 30)
        val outside = write("outside/big", 1000)
        Os.symlink(outside.parent!!, File(root, "cache/link").path)
        val stats = FileOpsImpl.pathStats(arrayOf("${root.path}/cache", "${root.path}/missing", "${root.path}/cache/a"))
        // 符号链接本身算一项（大小是链接内容的长度），不进去数
        val link = Os.lstat("${root.path}/cache/link").st_size
        assertArrayEquals(longArrayOf(FileOpsImpl.PATH_PRESENT, 4, 60 + link, FileOpsImpl.PATH_MISSING, 0, 0, FileOpsImpl.PATH_PRESENT, 1, 10), stats)
    }

    @Test
    fun largestChildrenComeFirst() {
        write("cache/small", 5)
        write("cache/dir/x", 50)
        write("cache/dir/y", 50)
        write("cache/mid", 60)
        val children = FileOpsImpl.largestChildren("${root.path}/cache", 2).toList()
        assertEquals(listOf("D|2|100|dir", "F|1|60|mid"), children)
    }

    @Test
    fun clearingEmptiesTheDirectoryButKeepsItAndNeverLeavesIt() {
        write("cache/a", 10)
        write("cache/sub/b", 20)
        val outside = write("outside/keep", 7)
        Os.symlink(outside.parent!!, File(root, "cache/sub/link").path)
        val result = FileOpsImpl.clearContentsUnchecked("${root.path}/cache")
        // 两个文件 + 链接本身（大小是链接内容的长度）
        assertEquals(3L, result[0])
        assertEquals(0L, result[2])
        assertTrue(result[1] > 30L)
        val cache = File(root, "cache")
        assertTrue(cache.isDirectory)
        assertEquals(0, cache.list()!!.size)
        // 链接指向的目录与文件原样保留
        assertTrue(outside.isFile)
    }

    @Test
    fun theGuardRefusesAnythingThatIsNotAQqCacheDirectory() {
        write("cache/a", 10)
        val result = FileOpsImpl.clearQqCache(arrayOf("${root.path}/cache"))
        assertEquals(-1L, result[0])
        assertTrue(File(root, "cache/a").isFile)
    }

    @Test
    fun walkingListsNestedFilesSkipsHiddenOnesAndPages() {
        write("v/2024-01/a.mp4", 3)
        write("v/2024-01/b.mp4", 4)
        write("v/thumbs/a.jpg", 1)
        write("v/.tmp/partial.mp4", 9)
        write("v/.nomedia", 0)
        write("v/c.mp4", 5)
        val base = "${root.path}/v"
        val first = FileOpsImpl.walkFiles(base, 0, 2).toList()
        assertEquals(FileOpsImpl.MORE_MARKER, first.last())
        val second = FileOpsImpl.walkFiles(base, 2, 2).toList()
        val all = (first + second).filter { it != FileOpsImpl.MORE_MARKER }
        assertFalse(second.contains(FileOpsImpl.MORE_MARKER))
        assertEquals(listOf("2024-01/a.mp4", "2024-01/b.mp4", "c.mp4", "thumbs/a.jpg"), all.map { it.split('|', limit = 3)[2] })
        assertEquals("3", all.first().split('|')[0])
    }
}
