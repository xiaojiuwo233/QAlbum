package com.xjw.qalbum.service.cleanup

import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xjw.qalbum.TestDatabase
import com.xjw.qalbum.addOrigins
import com.xjw.qalbum.appContext
import com.xjw.qalbum.data.db.dao.QqScopeIds
import com.xjw.qalbum.exec
import com.xjw.qalbum.familyPaths
import com.xjw.qalbum.fileops.inProcessFiles
import com.xjw.qalbum.imageRow
import com.xjw.qalbum.md5
import com.xjw.qalbum.qq.QqCachePaths
import com.xjw.qalbum.qqOrigin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** 删除规划：把同一张图的全部文件分成一组，并判断是否共用 */
@RunWith(AndroidJUnit4::class)
class PictureFamilyPlannerTest {
    @get:Rule val database = TestDatabase()
    private val db get() = database.db

    /** 放在内部存储，chmod 才有效 */
    private val root = File(appContext.filesDir, "planner-test/chatpic")
    private val bound = inProcessFiles()
    private var origins = 0

    @Before
    fun setUp() {
        root.parentFile!!.deleteRecursively()
    }

    @After
    fun tearDown() {
        root.parentFile!!.deleteRecursively()
    }

    private fun paths(md5: String) = familyPaths(md5, root.path).map(::File)

    /** 写文件；[indexed] 时同时入库 */
    private suspend fun file(file: File, indexed: Boolean = true, variantGroup: Long? = QqCachePaths.familyKey(file.path)): Long? {
        file.parentFile!!.mkdirs()
        file.writeBytes(ByteArray(64) { it.toByte() })
        file.setLastModified(1_700_000_000_000L)
        if (!indexed) return null
        val type = file.path.split('/').let { it[it.size - 3] }
        return db.imageDao().insert(imageRow(file.path, type, file.length(), file.lastModified(), variantGroup = variantGroup))
    }

    private suspend fun origin(md5: String, conversation: String, sender: String, vararg more: String) {
        db.addOrigins(qqOrigin("origin-${++origins}", md5, conversation, sender, others = more.toList()))
    }

    private suspend fun plan(ids: List<Long>, options: PictureDeleteOptions = PictureDeleteOptions(), scope: QqScopeIds? = null): List<PictureFileGroup> {
        val groups = ArrayList<PictureFileGroup>()
        PictureFamilyPlanner(db, root.path).batches(ids, options, bound, scope) { groups += it }
        return groups
    }

    private fun PictureFileGroup.files() = assets.map { File(it.path).name }.toSet()

    @Test
    fun oneMessageWithTwoMd5sIsOnePicture() = runBlocking {
        val (img, raw, thumb) = paths(md5(1))
        val imgId = file(img)!!
        file(raw)
        file(thumb)
        // 消息另记了一个 MD5：那一家只有原图
        val other = paths(md5(2))[1]
        file(other)
        origin(md5(1), "group", "alice", md5(2))
        // 另一张不相干的图
        file(paths(md5(3))[0])

        val group = plan(listOf(imgId)).single()
        assertNull(group.blocked)
        assertEquals(setOf(img.name, raw.name, thumb.name, other.name), group.files())
        // 按规则清理时，另一个 MD5 的图不一起处理
        assertEquals(setOf(img.name, raw.name, thumb.name), plan(listOf(imgId), PictureDeleteOptions(sameMessage = false)).single().files())
    }

    @Test
    fun aPathRecordedByOneMessageJoinsItsPicture() = runBlocking {
        val img = paths(md5(10))[0]
        val imgId = file(img)!!
        // 文件名推不出家族键，只能靠消息里的路径关联
        val odd = File(root, "chatimg/abc/Cache_1234")
        file(odd, indexed = false)
        // 这张图的消息里只有一条另记了路径，其余的只引用图片本身
        origin(md5(10), "group", "alice")
        origin(md5(10), "group", "bob")
        db.addOrigins(qqOrigin("origin-${++origins}", md5(10), "group", "carol", paths = listOf(odd.path)))
        // 不相干的图
        file(paths(md5(11))[0])
        origin(md5(11), "group", "alice")

        assertEquals(setOf(img.name, odd.name), plan(listOf(imgId)).single().files())
    }

    @Test
    fun mergedSentPreviewAndUnindexedAliasGoWithTheOriginal() = runBlocking {
        val (_, raw, thumb, hd) = paths(md5(4))
        val family = QqCachePaths.familyKey(raw.path)!!
        val rawId = file(raw)!!
        file(thumb)
        file(hd, indexed = false)
        val alias = File(raw.path + ".PNG")
        file(alias, indexed = false)
        // 自己发图时另存的预览，已并进原图那一家
        val preview = paths(md5(5))[0]
        val previewId = file(preview, variantGroup = family)!!

        val expected = setOf(raw.name, thumb.name, hd.name, alias.name, preview.name)
        assertEquals(expected, plan(listOf(rawId)).single().files())
        assertEquals(expected, plan(listOf(previewId)).single().files())
        // 不合并版本：只处理选中的文件
        assertEquals(setOf(raw.name), plan(listOf(rawId), PictureDeleteOptions(linkedVersions = false)).single().files())
    }

    @Test
    fun anEmptyFileLeftByQqDoesNotBlockThePicture() = runBlocking {
        val (img, raw, thumb) = paths(md5(12))
        val imgId = file(img)!!
        thumb.parentFile!!.mkdirs()
        thumb.createNewFile()
        assertEquals(setOf(img.name), plan(listOf(imgId)).single().files())
        // 入过库、后来被 QQ 清空的版本也一样；选中的是它时才要重新扫描
        val rawId = file(raw)!!
        raw.writeBytes(ByteArray(0))
        assertEquals(setOf(img.name), plan(listOf(imgId)).single().files())
        assertEquals(SkipReason.CHANGED, plan(listOf(rawId)).single().blocked)
    }

    /** QQ 重写过、不再让读的版本：没选中的留在原处，选中的说明无权访问，而不是让人重新扫描 */
    @Test
    fun changedVersionsThatCannotBeReadAreLeftOut() = runBlocking {
        val (img, raw, thumb) = paths(md5(15))
        val imgId = file(img)!!
        val rawId = file(raw)!!
        file(thumb)
        raw.appendBytes(byteArrayOf(1))
        assertEquals(SkipReason.CHANGED, plan(listOf(imgId)).single().blocked)
        Os.chmod(raw.path, 0)
        suspend fun check() {
            val group = plan(listOf(imgId)).single()
            assertNull(group.blocked)
            assertEquals(setOf(img.name, thumb.name), group.files())
        }
        check()
        assertEquals(SkipReason.DENIED, plan(listOf(rawId)).single().blocked)
        // 扫描把它隐藏之后也一样
        db.exec("UPDATE images SET status = 'missing' WHERE id = ?", rawId)
        check()
    }

    /** 像 Shizuku 那样进不了其中一个目录：里面的版本留在原处，其余照常处理；选中的在里面才不处理 */
    @Test
    fun versionsInDeniedFoldersAreLeftOut() = runBlocking {
        val (img, raw, thumb) = paths(md5(14))
        val imgId = file(img)!!
        val rawId = file(raw)!!
        file(thumb)
        // 目录进得去时一起处理
        assertEquals(setOf(img.name, raw.name, thumb.name), plan(listOf(imgId)).single().files())
        Os.chmod(raw.parent!!, 0)
        try {
            val group = plan(listOf(imgId)).single()
            assertNull(group.blocked)
            assertEquals(setOf(img.name, thumb.name), group.files())
            assertEquals(SkipReason.DENIED, plan(listOf(rawId)).single().blocked)
            // 不在里面的文件变过，仍要重新扫描
            thumb.appendBytes(byteArrayOf(1))
            assertEquals(SkipReason.CHANGED, plan(listOf(imgId)).single().blocked)
        } finally {
            Os.chmod(raw.parent!!, 0x1C0)
        }
    }

    @Test
    fun sharedPicturesFollowConversationsAndSenders() = runBlocking {
        val shared = file(paths(md5(6))[0])!!
        origin(md5(6), "group", "alice")
        origin(md5(6), "other", "bob")
        val own = file(paths(md5(7))[0])!!
        origin(md5(7), "group", "alice")
        origin(md5(7), "group", "alice")
        // 另一个 MD5 出现在别的会话：整张图也算共用
        val linked = file(paths(md5(8))[0])!!
        origin(md5(8), "group", "alice", md5(9))
        origin(md5(9), "other", "bob")

        val blocks = plan(listOf(shared, own, linked)).associate { group -> group.selectedIds.single() to group.blocked }
        assertEquals(mapOf(shared to SkipReason.SHARED, own to null, linked to SkipReason.SHARED), blocks)
        assertEquals(setOf(null), plan(listOf(shared, own, linked), PictureDeleteOptions(includeShared = true)).map { it.blocked }.toSet())
        // 限定来源：范围之外也有才算共用
        val sources = db.qqSourceDao()
        val group = QqScopeIds(conversationId = sources.facetId(0, "group"))
        val inGroup = plan(listOf(shared, own), scope = group).associate { it.selectedIds.single() to it.blocked }
        assertEquals(mapOf(shared to SkipReason.SHARED, own to null), inGroup)
        val bySender = plan(listOf(own), scope = group.copy(senderId = sources.facetId(1, "alice"))).single()
        assertNull(bySender.blocked)
    }
}
