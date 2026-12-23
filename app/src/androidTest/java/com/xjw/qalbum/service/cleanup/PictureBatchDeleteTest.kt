package com.xjw.qalbum.service.cleanup

import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xjw.qalbum.TestDatabase
import com.xjw.qalbum.TestSettings
import com.xjw.qalbum.access.AccessManager
import com.xjw.qalbum.addOrigins
import com.xjw.qalbum.appContext
import com.xjw.qalbum.data.db.entity.QuarantineEntity
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.exec
import com.xjw.qalbum.familyPaths
import com.xjw.qalbum.fileops.BoundFileOps
import com.xjw.qalbum.fileops.FileOpsImpl
import com.xjw.qalbum.fileops.IFileOps
import com.xjw.qalbum.fileops.InProcessFileOps
import com.xjw.qalbum.fileops.inProcessFiles
import com.xjw.qalbum.imageRow
import com.xjw.qalbum.int
import com.xjw.qalbum.md5
import com.xjw.qalbum.qq.QqSourceScope
import com.xjw.qalbum.qq.QqSourceStatsBuilder
import com.xjw.qalbum.qqOrigin
import com.xjw.qalbum.solidJpeg
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File

/**
 * 批量移入回收站 / 永久删除 / 清空回收站：整批处理后的文件、记录、图片状态与缩略图（文件操作在本进程内执行，
 * 走与特权进程相同的 [FileOpsImpl]），以及删除确认弹窗里「共用」的张数。
 */
@RunWith(AndroidJUnit4::class)
class PictureBatchDeleteTest {
    @get:Rule val database = TestDatabase("batch-delete-test.db")
    @get:Rule val testSettings = TestSettings()
    private val db get() = database.db
    private val root = File(appContext.getExternalFilesDir(null), "batch-delete-test/chatpic")
    private val trash = File(appContext.getExternalFilesDir(null), "quarantine")
    private val bound = inProcessFiles()
    private val hd = solidJpeg(480, 360)

    @Test
    fun jpegAliasIsQuarantinedRestoredAndProtectedWithItsFamily() = runBlocking {
        val (families, ids) = seed(1)
        val family = families.single()
        val sources = db.qqSourceDao()
        db.addOrigins(qqOrigin("origin", md5(1), senderName = "Alice"))
        sources.reconcileLinks()
        QqSourceStatsBuilder(db).rebuild {}
        // .jpg 尚未扫描入库，仍应由精确缓存名发现并一起清理。
        val jpg = File(family.raw.path + ".jpg")
        family.raw.copyTo(jpg)
        val expected = family.raw.readBytes()
        val files = family.files + jpg
        val bytes = files.sumOf { it.length() }
        val ops = operations(manager())
        var result = PictureDeleteResult()
        val planner = PictureFamilyPlanner(db, root.path)
        planner.batches(ids, PictureDeleteOptions(), bound) { groups -> result += ops.quarantineAll(groups, "测试", Long.MAX_VALUE) }
        assertEquals(PictureDeleteResult(pictures = 1, files = 5, selectedProcessed = 1, bytes = bytes), result)
        assertTrue(files.none { it.exists() })
        val head = db.cleanupDao().listQuarantinePaged(0, 10).single()
        val records = db.cleanupDao().getQuarantineGroup(head.groupId!!)
        assertEquals(files.map { it.path }.toSet(), records.map { it.originalPath }.toSet())
        assertEquals(LinkedPictureOperations.RestoreOutcome.RESTORED, ops.restore(records).outcome)
        assertTrue(files.all { it.isFile })
        assertArrayEquals(expected, jpg.readBytes())
        assertEquals(0, db.int("SELECT COUNT(*) FROM quarantine"))

        val jpgId = db.imageDao().getAnyByPaths(listOf(jpg.path)).single().id
        assertEquals("Alice", sources.observeImageOrigins(jpgId).first().single().senderName)
        // 归档（照常显示）后整组受保护
        db.imageDao().archive(listOf(jpgId), hidden = false)
        planner.batches(ids, PictureDeleteOptions(), bound) { groups ->
            assertEquals(PictureFileGroup.Block.PROTECTED, groups.single().blocked)
            assertEquals(PictureDeleteResult(skipped = 1), ops.permanentlyDeleteAll(groups))
        }
        assertTrue(files.all { it.isFile })
        db.imageDao().unarchive(listOf(jpgId))
        // 从 .jpg 本身发起清理也包含原图、预览图和两份缩略图。
        planner.batches(listOf(jpgId), PictureDeleteOptions(), bound) { groups ->
            assertEquals(PictureDeleteResult(pictures = 1, files = 5, selectedProcessed = 1, bytes = bytes), ops.permanentlyDeleteAll(groups))
        }
        assertTrue(files.none { it.exists() })
    }

    @Before
    fun setUp() {
        root.parentFile!!.deleteRecursively()
        trash.deleteRecursively()
    }

    @After
    fun tearDown() {
        root.parentFile!!.deleteRecursively()
        trash.deleteRecursively()
    }

    private class Family(val img: File, val raw: File, val thumb: File, val hd: File) {
        val files get() = listOf(img, raw, thumb, hd)
    }

    /** 每张图有原图 / 预览图 / 缩略图（已入库）与高清缩略图（未入库，删除时登记）；返回各组与所选的原图 id */
    private suspend fun seed(count: Int): Pair<List<Family>, List<Long>> {
        val raw = solidJpeg(1600, 1200)
        val img = solidJpeg(800, 600)
        val thumb = solidJpeg(198, 149)
        val mtime = 1_700_000_000_000L
        val families = (1..count).map { i ->
            val (a, b, c, d) = familyPaths(md5(i), root.path).map(::File)
            Family(a, b, c, d).also { family ->
                listOf(family.img to img, family.raw to raw, family.thumb to thumb, family.hd to hd).forEach { (file, bytes) ->
                    file.parentFile!!.mkdirs()
                    file.writeBytes(bytes)
                    file.setLastModified(mtime)
                }
            }
        }
        val rows = families.flatMap { family ->
            listOf(family.img to "chatimg", family.raw to "chatraw", family.thumb to "chatthumb").map { (file, type) ->
                imageRow(file.path, type, file.length(), mtime)
            }
        }
        db.imageDao().insertAll(rows)
        val ids = db.imageDao().getAnyByPaths(families.map { it.raw.path }).associate { it.path to it.id }
        return families to families.map { ids.getValue(it.raw.path) }
    }

    private fun manager(settings: SettingsRepository = GlobalContext.get().get()): QuarantineManager {
        val koin = GlobalContext.get()
        return QuarantineManager(appContext, koin.get(), db, db.imageDao(), db.cleanupDao(), settings, koin.get(), archive())
    }

    private fun archive() = ArchiveManager(db, GlobalContext.get().get<SettingsRepository>(), GlobalContext.get().get<CoroutineScope>())

    private suspend fun operations(manager: QuarantineManager, files: BoundFileOps = bound) =
        manager.linkedOperations(files, GlobalContext.get().get<AccessManager>().current())


    private fun records(): List<List<String?>> = db.query("SELECT state, thumbnail_path, quarantine_path, group_id FROM quarantine", null).use { c ->
        generateSequence { if (c.moveToNext()) listOf(c.getString(0), c.getString(1), c.getString(2), c.getString(3)) else null }.toList()
    }

    @Test
    fun deleteFactsSizeCountsOnlyWhatWillBeDeleted() = runBlocking {
        val (families, ids) = seed(3)
        // 第一张在两个会话里出现过，第二张已归档，第三张没有来源
        db.addOrigins(qqOrigin("a1", md5(1), "group", "alice"), qqOrigin("a2", md5(1), "other", "bob"))
        db.qqSourceDao().reconcileLinks()
        db.imageDao().archive(listOf(ids[1]), hidden = false)
        val own = families[0].raw.length()
        // 高清缩略图还没入库，不算
        val all = own + families[0].img.length() + families[0].thumb.length()
        val manager = manager(testSettings.repository)
        val facts = manager.deleteFacts(ids)
        fun bytes(linked: Boolean, shared: Boolean) = facts.bytes(PictureDeleteOptions(linkedVersions = linked, includeShared = shared))
        assertEquals(listOf(1, 1), listOf(facts.protectedCount, facts.shared))
        assertEquals(listOf(own, all, 2 * own, 2 * all), listOf(bytes(false, false), bytes(true, false), bytes(false, true), bytes(true, true)))
        // 归档页里删除：归档的也算
        assertEquals(2 * all, manager.deleteFacts(ids, includeArchived = true).bytes(PictureDeleteOptions()))
    }

    @Test
    fun deleteFactsCountSharedPicturesFromTheProjectionOnceItIsCurrent() = runBlocking {
        val (_, ids) = seed(3)
        val shared = ids.first()
        // 第一张在两个会话里出现过，第二张只在一个会话里（两条消息），第三张没有来源
        db.addOrigins(
            qqOrigin("a1", md5(1), "group", "alice"), qqOrigin("a2", md5(1), "other", "bob"),
            qqOrigin("b1", md5(2), "group", "alice"), qqOrigin("b2", md5(2), "group", "alice"),
        )
        db.qqSourceDao().reconcileLinks()
        val settings = testSettings.repository
        val manager = manager(settings)
        suspend fun sharedCounts() = listOf(null, QqSourceScope(groupKey = "group"), QqSourceScope(groupKey = "group", senderKey = "alice"))
            .map { scope -> manager.deleteFacts(ids, scope).shared }

        // 统计还没整理（标着脏）：逐条消息核对
        assertEquals(listOf(1, 1, 1), sharedCounts())
        // 整理之后按投影算，结果相同
        QqSourceStatsBuilder(db).rebuild {}
        assertEquals(listOf(1, 1, 1), sharedCounts())

        // 抽掉投影里的一行（只为看出用的是哪一边）：投影与关联一致时用投影
        db.exec("DELETE FROM qq_image_contexts WHERE image_id = $shared AND conversation_id = (SELECT id FROM qq_source_facets WHERE kind = 0 AND `key` = 'other')")
        assertEquals(listOf(0, 0, 0), sharedCounts())
        // 有读取进行到一半（新关联还没投影）、或者在等整体重建时，回到逐条消息核对
        settings.setQqReadBaseline("0:0:0:0")
        assertEquals(listOf(1, 1, 1), sharedCounts())
        settings.setQqReadBaseline(null)
        db.qqSourceDao().markDirty()
        assertEquals(listOf(1, 1, 1), sharedCounts())
    }

    @Test
    fun quarantineWholeBatchThenPurge() = runBlocking {
        val (families, ids) = seed(30)
        val bytes = families.sumOf { family -> family.files.sumOf { it.length() } }
        val manager = manager()
        val ops = operations(manager)
        var result = PictureDeleteResult()
        PictureFamilyPlanner(db, root.path).batches(ids, PictureDeleteOptions(), bound) { groups -> result += ops.quarantineAll(groups, "测试", Long.MAX_VALUE) }
        assertEquals(PictureDeleteResult(pictures = 30, files = 120, selectedProcessed = 30, bytes = bytes), result)
        assertEquals(0, families.sumOf { family -> family.files.count { it.exists() } })
        assertEquals(120, db.int("SELECT COUNT(*) FROM images WHERE status = 'quarantined'"))
        val records = records()
        assertEquals(setOf("ready"), records.map { it[0] }.toSet())
        records.forEach { assertTrue(File(it[2]!!).isFile) }
        // 每组一张缩略图、组内共用；高清缩略图本身就小，原样存下
        val byGroup = records.groupBy { it[3] }
        assertEquals(30, byGroup.size)
        byGroup.values.forEach { group ->
            assertEquals(1, group.map { it[1] }.toSet().size)
            assertArrayEquals(hd, File(group.first()[1]!!).readBytes())
        }

        var afterId = 0L
        var purged = 0
        while (true) {
            val page = db.cleanupDao().listQuarantinePaged(afterId, 200)
            if (page.isEmpty()) break
            afterId = page.last().id
            purged += manager.purgeByRecords(page)
        }
        assertEquals(30, purged)
        assertEquals(0, db.int("SELECT COUNT(*) FROM quarantine"))
        assertEquals(120, db.int("SELECT COUNT(*) FROM images WHERE status = 'deleted'"))
        assertEquals(0, trash.walk().count { it.isFile })
    }

    @Test
    fun archivedPicturesAreDeletedOnlyFromTheArchiveAndRestoreIntoIt() = runBlocking {
        val (families, ids) = seed(3)
        val bytes = families.sumOf { family -> family.files.sumOf { it.length() } }
        db.imageDao().archive(ids, hidden = true)
        val ops = operations(manager())
        val planner = PictureFamilyPlanner(db, root.path)
        var result = PictureDeleteResult()
        // 其他入口：归档的图不在可删除的范围里
        planner.batches(ids, PictureDeleteOptions(), bound) { groups -> result += ops.quarantineAll(groups, "测试", Long.MAX_VALUE) }
        assertEquals(PictureDeleteResult(), result)
        assertTrue(families.all { family -> family.files.all { it.isFile } })
        // 归档页删除：连同还没入库的高清缩略图一起移入回收站，归档标记保留
        planner.batches(ids, PictureDeleteOptions(includeArchived = true), bound) { groups ->
            result += ops.quarantineAll(groups, "测试", Long.MAX_VALUE, archived = true)
        }
        assertEquals(PictureDeleteResult(pictures = 3, files = 12, selectedProcessed = 3, bytes = bytes), result)
        assertEquals(0, families.sumOf { family -> family.files.count { it.exists() } })
        assertEquals(9, db.int("SELECT COUNT(*) FROM images WHERE status = 'quarantined' AND is_protected = 1"))
        // 恢复后回到归档（整张图，包括后来登记的高清缩略图）
        val head = db.cleanupDao().listQuarantinePaged(0, 10).first()
        assertEquals(LinkedPictureOperations.RestoreOutcome.RESTORED, ops.restore(db.cleanupDao().getQuarantineGroup(head.groupId!!)).outcome)
        archive().sync(visible = false)
        assertEquals(4, db.int("SELECT COUNT(*) FROM images WHERE status = 'archived' AND is_protected = 1"))
    }

    @Test
    fun restoreCanKeepFilesQqDownloadedAgain() = runBlocking {
        val (families, ids) = seed(1)
        val family = families.single()
        val originals = family.files.associate { it.path to it.readBytes() }
        // 从归档里删的：恢复后要回到归档
        db.imageDao().archive(ids, hidden = false)
        val ops = operations(manager())
        PictureFamilyPlanner(db, root.path).batches(ids, PictureDeleteOptions(includeArchived = true), bound) { groups ->
            ops.quarantineAll(groups, "测试", Long.MAX_VALUE, archived = true)
        }
        assertTrue(family.files.none { it.exists() })
        val records = db.cleanupDao().getQuarantineGroup(db.cleanupDao().listQuarantinePaged(0, 10).single().groupId!!)
        val oldRaw = records.single { it.originalPath == family.raw.path }.imageId

        // QQ 又下载了原图（扫描已入库）和预览图（还没扫描）
        val again = solidJpeg(1600, 1200).copyOf(30_000)
        family.raw.writeBytes(again)
        family.img.writeBytes(again)
        val newRaw = db.imageDao().insert(imageRow(family.raw.path, "chatraw", again.size.toLong(), mtime = 1))
        // 默认不动：整组留在回收站
        assertEquals(LinkedPictureOperations.RestoreOutcome.OCCUPIED, ops.restore(records).outcome)
        assertEquals(records.size, db.int("SELECT COUNT(*) FROM quarantine"))

        // 用现有的文件：原图、预览图保持 QQ 的新文件，其余从回收站送回；回收站清空
        val result = ops.restore(records, keepExisting = true)
        assertEquals(LinkedPictureOperations.RestoreOutcome.RESTORED, result.outcome)
        assertArrayEquals(again, family.raw.readBytes())
        assertArrayEquals(again, family.img.readBytes())
        assertArrayEquals(originals.getValue(family.thumb.path), family.thumb.readBytes())
        assertArrayEquals(originals.getValue(family.hd.path), family.hd.readBytes())
        assertEquals(0, db.int("SELECT COUNT(*) FROM quarantine"))
        assertEquals(0, trash.walk().count { it.isFile })
        // 旧原图记录作废，新原图接着归档；预览图的旧记录指回原位置
        assertEquals("deleted", db.imageDao().getById(oldRaw)!!.status)
        assertEquals(listOf(newRaw), result.archive)
        assertEquals(family.img.path, db.imageDao().getAnyByPaths(listOf(family.img.path)).single().path)
    }

    /** QQ 又下载过、后来又没了：库里还留着那一行，磁盘上没有文件。照常恢复，不能当成已有文件把回收站里的删掉 */
    @Test
    fun restoreIgnoresRowsWhoseFileIsGone() = runBlocking {
        val (families, ids) = seed(2)
        val originals = families.associate { it.raw to it.raw.readBytes() }
        val ops = operations(manager())
        moveToTrash(ops, ids)
        val stale = families.zip(listOf("missing", "active")).map { (family, status) ->
            db.imageDao().insert(imageRow(family.raw.path, "chatraw", 30_000, mtime = 1, status = status))
        }
        trashedGroups().forEach { assertEquals(LinkedPictureOperations.RestoreOutcome.RESTORED, ops.restore(it).outcome) }
        originals.forEach { (file, bytes) -> assertArrayEquals(bytes, file.readBytes()) }
        assertEquals(0, db.int("SELECT COUNT(*) FROM quarantine"))
        assertEquals(ids, families.map { db.imageDao().getAnyByPaths(listOf(it.raw.path)).single().id })
        stale.forEach { assertEquals("missing", db.imageDao().getById(it)!!.status) }
    }

    /** 同一张图删过两次（中间 QQ 又下载过）：一起恢复时先送回一份，另一份算原位置已有文件，不连累同批的其他图 */
    @Test
    fun restoreOneOfTwoCopiesOfThePicture() = runBlocking {
        val (families, ids) = seed(2)
        val ops = operations(manager())
        moveToTrash(ops, ids)
        val twice = families.first()
        twice.raw.writeBytes(solidJpeg(1600, 1200))
        twice.raw.setLastModified(1_700_000_100_000L)
        moveToTrash(ops, listOf(db.imageDao().insert(imageRow(twice.raw.path, "chatraw", twice.raw.length(), 1_700_000_100_000L))))
        val groups = trashedGroups()
        assertEquals(3, groups.size)

        val results = ops.restoreGroups(groups).map { it.outcome }
        assertEquals(1, results.count { it == LinkedPictureOperations.RestoreOutcome.OCCUPIED })
        assertEquals(2, results.count { it == LinkedPictureOperations.RestoreOutcome.RESTORED })
        assertTrue(families.all { family -> family.files.all { it.isFile } })

        // 剩下的一份用现有的文件：副本删掉，图库里还是一张
        val rest = trashedGroups()
        assertEquals(LinkedPictureOperations.RestoreOutcome.RESTORED, ops.restoreGroups(rest, keepExisting = true).single().outcome)
        assertEquals(0, db.int("SELECT COUNT(*) FROM quarantine"))
        assertEquals(0, trash.walk().count { it.isFile })
        assertEquals(1, db.int("SELECT COUNT(*) FROM images WHERE path = ? AND status = 'active'", twice.raw.path))
    }

    /** 恢复时原来的分桶目录、来源目录已经不在（重装过 QQ）：补建后照常送回 */
    @Test
    fun restoreRecreatesMissingFolders() = runBlocking {
        for (renames in listOf(true, false)) {
            val files = inProcessFiles(renames)
            val (families, ids) = seed(1)
            val contents = families.single().files.associateWith { it.readBytes() }
            val ops = operations(manager(), files)
            moveToTrash(ops, ids, files)
            root.listFiles()!!.forEach { it.deleteRecursively() }
            assertEquals(LinkedPictureOperations.RestoreOutcome.RESTORED, ops.restore(trashedGroups().single()).outcome)
            contents.forEach { (file, bytes) -> assertArrayEquals(bytes, file.readBytes()) }
            db.exec("DELETE FROM images")
        }
    }

    /** 复制进回收站途中进程没了：半截的、完整的副本都作废，图片放回原样 */
    @Test
    fun copiesLeftByAnInterruptedMoveAreDropped() = runBlocking {
        val (families, ids) = seed(2)
        val ops = operations(manager())
        trash.mkdirs()
        val copies = families.mapIndexed { i, family ->
            val stamp = bound.callWithTimeout { it.statFiles(arrayOf(family.raw.path)) }.single().split('|')[3]
            val copy = File(trash, "copy_$i")
            copy.writeBytes(family.raw.readBytes().let { if (i == 0) it.copyOf(it.size / 2) else it })
            db.cleanupDao().insertQuarantineAll(
                listOf(
                    QuarantineEntity(
                        imageId = ids[i], originalPath = family.raw.path, quarantinePath = copy.path, reason = "测试", size = family.raw.length(),
                        quarantinedAt = 1, expiresAt = Long.MAX_VALUE, state = "pending", groupId = "g$i", fileCount = 1, sourceStamp = stamp,
                    ),
                ),
            )
            db.exec("UPDATE images SET status = 'quarantine_pending' WHERE id = ${ids[i]}")
            copy
        }
        for (i in ids.indices) ops.reconcileByRecord(db.cleanupDao().getQuarantineGroup("g$i").single())
        assertEquals(0, db.int("SELECT COUNT(*) FROM quarantine"))
        ids.forEach { assertEquals("active", db.imageDao().getById(it)!!.status) }
        assertTrue(families.all { it.raw.isFile })
        assertTrue(copies.none { it.exists() })
    }

    /** 复制进回收站途中点停止：交给特权进程的那几批删完才对账，每个文件要么在原处、要么在回收站，不多不少 */
    @Test
    fun stoppingACopyLosesNothing() = runBlocking {
        val (families, ids) = seed(101)
        lateinit var job: Job
        val slow = object : IFileOps by InProcessFileOps(renames = false) {
            override fun deleteFilesChecked(paths: Array<String>, stamps: Array<String>): BooleanArray {
                job.cancel()
                Thread.sleep(200)
                return FileOpsImpl.deleteFilesChecked(paths, stamps)
            }
        }
        val files = BoundFileOps(slow) {}
        val ops = operations(manager(), files)
        job = launch(Dispatchers.Default) { moveToTrash(ops, ids, files) }
        job.join()

        val kept = records().associate { it[2]!! to it[0] }
        assertEquals(setOf("ready"), kept.values.toSet())
        assertEquals(kept.keys, trash.listFiles()!!.filter { it.isFile }.map { it.path }.toSet())
        val inPlace = families.sumOf { family -> family.files.count { it.isFile } }
        assertEquals(families.size * 4, inPlace + kept.size)
        assertTrue("$inPlace", inPlace > 0 && kept.isNotEmpty())
        assertEquals(0, db.int("SELECT COUNT(*) FROM images WHERE status = 'quarantine_pending'"))
    }

    private suspend fun moveToTrash(ops: LinkedPictureOperations, ids: List<Long>, files: BoundFileOps = bound) =
        PictureFamilyPlanner(db, root.path).batches(ids, PictureDeleteOptions(), files) { groups -> ops.quarantineAll(groups, "测试", Long.MAX_VALUE) }

    private suspend fun trashedGroups() = db.cleanupDao().listQuarantinePaged(0, 100).map { db.cleanupDao().getQuarantineGroup(it.groupId!!) }

    @Test
    fun permanentDeleteSkipsThumbnails() = runBlocking {
        val (families, ids) = seed(30)
        val bytes = families.sumOf { family -> family.files.sumOf { it.length() } }
        val ops = operations(manager())
        var result = PictureDeleteResult()
        PictureFamilyPlanner(db, root.path).batches(ids, PictureDeleteOptions(), bound) { groups -> result += ops.permanentlyDeleteAll(groups) }
        assertEquals(PictureDeleteResult(pictures = 30, files = 120, selectedProcessed = 30, bytes = bytes), result)
        assertEquals(0, families.sumOf { family -> family.files.count { it.exists() } })
        assertEquals(0, db.int("SELECT COUNT(*) FROM quarantine"))
        assertEquals(120, db.int("SELECT COUNT(*) FROM images WHERE status = 'deleted'"))
        assertEquals(0, trash.walk().count { it.isFile })
    }

    @Test
    fun copiesWhenRenameIsRefused() = runBlocking {
        val (families, ids) = seed(12)
        val ops = operations(manager(), inProcessFiles(renames = false))
        val sizes = families.flatMap { it.files }.associate { it.name to it.length() }
        val contents = families.flatMap { it.files }.associate { it.path to it.readBytes() }
        val mtimes = families.flatMap { it.files }.associate { it.path to it.lastModified() }
        var result = PictureDeleteResult()
        PictureFamilyPlanner(db, root.path).batches(ids, PictureDeleteOptions(), bound) { groups -> result += ops.quarantineAll(groups, "测试", Long.MAX_VALUE) }
        assertEquals(PictureDeleteResult(pictures = 12, files = 48, selectedProcessed = 12, bytes = sizes.values.sum()), result)
        assertEquals(0, families.sumOf { family -> family.files.count { it.exists() } })
        // 复制用的描述符都关了：不关的话清空回收站也不还空间
        val open = File("/proc/self/fd").listFiles().orEmpty().mapNotNull { runCatching { Os.readlink(it.path) }.getOrNull() }
        assertEquals(emptyList<String>(), open.filter { it.startsWith(trash.path) })
        val records = records()
        assertEquals(48, records.count { it[0] == "ready" })
        records.forEach { record ->
            val copy = File(record[2]!!)
            assertEquals(sizes.getValue(copy.name.substringAfter('_').substringAfter('_')), copy.length())
        }

        // 恢复时改名同样送不回去（各应用目录有各自的存储配额）：复制回原位置，内容与修改时间不变，回收站副本删掉
        records.map { it[3]!! }.distinct().forEach { group ->
            assertEquals(LinkedPictureOperations.RestoreOutcome.RESTORED, ops.restore(db.cleanupDao().getQuarantineGroup(group)).outcome)
        }
        contents.forEach { (path, bytes) ->
            assertArrayEquals(bytes, File(path).readBytes())
            assertEquals(mtimes.getValue(path), File(path).lastModified())
        }
        assertEquals(0, db.int("SELECT COUNT(*) FROM quarantine"))
        assertTrue(records.none { File(it[2]!!).exists() })
    }

    @Test
    fun fileChangedMidBatchRollsBackOnlyItsGroup() = runBlocking {
        val (families, ids) = seed(10)
        val ops = operations(manager())
        val changed = families[3]
        val bytes = families.filter { it !== changed }.sumOf { family -> family.files.sumOf { it.length() } }
        var result = PictureDeleteResult()
        PictureFamilyPlanner(db, root.path).batches(ids, PictureDeleteOptions(), bound) { groups ->
            // 规划之后 QQ 改写了其中一张原图：这一组整组放回原处，其余照常移入
            changed.raw.appendBytes(byteArrayOf(1))
            result += ops.quarantineAll(groups, "测试", Long.MAX_VALUE)
        }
        assertEquals(PictureDeleteResult(pictures = 9, files = 36, selectedProcessed = 9, skipped = 1, bytes = bytes), result)
        assertTrue(changed.files.all { it.isFile })
        assertEquals(0, families.filter { it !== changed }.sumOf { family -> family.files.count { it.exists() } })
        assertEquals(36, db.int("SELECT COUNT(*) FROM quarantine WHERE state = 'ready'"))
        assertEquals(2, db.int("SELECT COUNT(*) FROM images WHERE status = 'active'"))
        // 回滚的组不留缩略图
        assertEquals(9, File(trash, "thumb").listFiles().orEmpty().size)
    }
}
