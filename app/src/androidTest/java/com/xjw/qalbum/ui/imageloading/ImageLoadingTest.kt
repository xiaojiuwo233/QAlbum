package com.xjw.qalbum.ui.imageloading

import android.graphics.drawable.Animatable
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil3.Image
import coil3.asDrawable
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import com.xjw.qalbum.TestSettings
import com.xjw.qalbum.access.AccessManager
import com.xjw.qalbum.access.DirectFileAccess
import com.xjw.qalbum.access.FileAccessProvider
import com.xjw.qalbum.access.ShizukuFileAccess
import com.xjw.qalbum.appContext
import com.xjw.qalbum.familyPaths
import com.xjw.qalbum.fileops.BoundFileOps
import com.xjw.qalbum.fileops.inProcessFiles
import com.xjw.qalbum.imageRow
import com.xjw.qalbum.md5
import com.xjw.qalbum.service.demo.DemoMode
import com.xjw.qalbum.solidJpeg
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.InputStream

/** 图片加载：直接解码特权进程打开的文件，格子先读更小的版本，看图在读不了时换一个版本，连接就绪前读过的存入缓存 */
@RunWith(AndroidJUnit4::class)
class ImageLoadingTest {
    @get:Rule
    val settings = TestSettings()

    private val root = File(appContext.filesDir, "loading")
    private val slowReads = ArrayList<String>()
    private val slow = object : FileAccessProvider by ShizukuFileAccess({ null }) {
        override suspend fun readFile(path: String): InputStream = File(path).inputStream().also { slowReads += path }
    }

    @After
    fun clean() {
        root.deleteRecursively()
    }

    @Test
    fun tileReadsASmallerVersionAndSkipsAnEmptyThumbnail() = runBlocking {
        val (preview, original, _, hd) = familyPaths(md5(1), root.path)
        write(original, solidJpeg(400, 100))
        write(preview, solidJpeg(100, 100))
        write(hd, ByteArray(0))
        val image = imageRow(original, "chatraw")
        assertEquals(1, ratio(load(ImageEntityModel(image, tile = true))))
        assertEquals(4, ratio(load(ImageEntityModel(image))))
        assertEquals(emptyList<String>(), slowReads)
    }

    /** 扫描之后原图被 QQ 删掉或不再让读：看图改读还在的版本，都没有才算失败 */
    @Test
    fun theViewerShowsAnotherVersionWhenItsFileIsGone() = runBlocking {
        val (preview, original, _, hd) = familyPaths(md5(2), root.path)
        write(preview, solidJpeg(400, 100))
        write(hd, solidJpeg(100, 100))
        val image = imageRow(original, "chatraw")
        assertEquals(4, ratio(load(ImageEntityModel(image))))
        File(preview).delete()
        write(original, ByteArray(0))
        assertEquals(1, ratio(load(ImageEntityModel(image))))
        File(hd).delete()
        assertTrue(runCatching { load(ImageEntityModel(image)) }.isFailure)
    }

    @Test
    fun gifPlaysFromTheDescriptor() = runBlocking {
        val file = write("${root.path}/a.gif", GIF)
        for (model in listOf(ImageEntityModel(imageRow(file.path, "chatimg", animated = true, mime = "image/gif")), FileAccessPath(file.path))) {
            assertTrue(load(model).asDrawable(appContext.resources) is Animatable)
        }
    }

    @Test
    fun withoutThePrivilegedProcessAPictureIsReadOnceAndKept() = runBlocking {
        val file = write("${root.path}/b.jpg", solidJpeg(400, 100))
        val loader = loader { null }
        val image = imageRow(file.path, "chatimg", size = file.length(), mtime = System.nanoTime())
        repeat(2) {
            assertEquals(4, ratio(load(ImageEntityModel(image), loader)))
            loader.memoryCache?.clear()
        }
        assertEquals(listOf(file.path), slowReads)
        // 大小对不上（文件换过了）：照样显示，不存
        val changed = image.copy(size = 1)
        assertEquals(4, ratio(load(ImageEntityModel(changed), loader)))
        assertNull(loader.diskCache!!.openSnapshot(entityDiskKey(changed)))
    }

    private fun loader(bind: () -> BoundFileOps?) = runBlocking {
        val access = AccessManager(settings.repository, slow, slow, DirectFileAccess(appContext, settings.repository))
        val fastPath = FdFastPath(access) { bind() }
        fastPath.awaitReady(500)
        buildImageLoader(appContext, access, fastPath, DemoMode(settings.repository, settings.scope))
    }

    private suspend fun load(model: Any, loader: coil3.ImageLoader = loader { inProcessFiles() }): Image =
        when (val result = loader.execute(ImageRequest.Builder(appContext).data(model).size(64).build())) {
            is SuccessResult -> result.image
            is ErrorResult -> throw result.throwable
        }

    private fun ratio(image: Image) = image.width / image.height

    private fun write(path: String, bytes: ByteArray) = File(path).apply { parentFile!!.mkdirs(); writeBytes(bytes) }

    private companion object {
        /** 1×1、两帧的 GIF */
        val GIF: ByteArray = (
            "47494638396101000100800000000000ffffff21ff0b4e45545343415045322e300301000000" +
                "21f904000a0000002c000000000100010000020244010021f904000a0000002c00000000010001000002024c01003b"
            ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
