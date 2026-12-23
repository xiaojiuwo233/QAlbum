package com.xjw.qalbum.qq

import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xjw.qalbum.CHATPIC
import com.xjw.qalbum.TestDatabase
import com.xjw.qalbum.TestSettings
import com.xjw.qalbum.appContext
import com.xjw.qalbum.data.db.QqSourceStatsSql
import com.xjw.qalbum.data.db.dao.QqContent
import com.xjw.qalbum.data.db.dao.QqScopeIds
import com.xjw.qalbum.data.db.dao.QqScopeSql
import com.xjw.qalbum.data.db.entity.QqAutoArchiveEntity
import com.xjw.qalbum.data.db.entity.QqReadMarkEntity
import com.xjw.qalbum.data.db.entity.QqSourceAccountEntity
import com.xjw.qalbum.exec
import com.xjw.qalbum.fileops.QqReadAccess
import com.xjw.qalbum.imageRow
import com.xjw.qalbum.int
import com.xjw.qalbum.long
import com.xjw.qalbum.protobuf
import com.xjw.qalbum.reconcileLinks
import com.xjw.qalbum.service.cleanup.ArchiveManager
import com.xjw.qalbum.service.cleanup.rules.CleanupRule
import com.xjw.qalbum.service.cleanup.rules.RuleSql
import kotlinx.coroutines.runBlocking
import net.zetetic.database.sqlcipher.SQLiteConnection
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteDatabaseHook
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.random.Random

/**
 * 读取聊天来源的全过程：按 QQ 的加密参数造一份 nt_msg.db 只读副本，跑 [QqSourceImporter]，再核对
 * 读取时间（完整读取 / 删消息后重读 / 增量读取）、图片属性、按聊天的两条规则、按时间清理与自动归档；
 * 以及从带 QQ 文件头、开着 WAL 的原文件复制副本（[QqSnapshotCopier]，Android 9 起走 sendfile）。
 */
@RunWith(AndroidJUnit4::class)
class QqSourceImporterTest {
    @get:Rule val database = TestDatabase()
    @get:Rule val testSettings = TestSettings()
    private val db get() = database.db
    private val root = CHATPIC
    private val account = QqAccount("account-key", "u_owner")
    private val header = QqCipherHeader("0123456789abcdef", "HMAC_SHA1", "PBKDF2_HMAC_SHA512")
    private val day = 24L * 60 * 60 * 1000
    private val now = 1_760_000_000_000L
    private lateinit var directory: File

    @Before
    fun setUp() {
        System.loadLibrary("sqlcipher")
        directory = File(appContext.cacheDir, "qq-source-snapshots/${UUID.randomUUID()}").apply { mkdirs() }
        messages { db ->
            listOf("group_msg_table", "c2c_msg_table").forEach { table ->
                db.execSQL(
                    "CREATE TABLE $table (\"40001\" INTEGER, \"40020\" TEXT, \"40021\" TEXT, \"40027\" INTEGER, \"40030\" INTEGER, " +
                        "\"40033\" INTEGER, \"40050\" INTEGER, \"40090\" TEXT, \"40093\" TEXT, \"40011\" INTEGER, \"40800\" BLOB, \"40900\" BLOB)",
                )
            }
        }
    }

    @After
    fun tearDown() {
        directory.parentFile?.deleteRecursively()
    }

    @Test
    fun fullReadsMarkMessagesAndIncrementalReadsOnlyParseNewOnes() = runBlocking {
        val old = now - 200 * day
        val recent = now - 10 * day
        // 群 1001：Alice 的照片（原图发送）、Bob 发的也在私聊里出现的图、最近的 GIF
        val photo = picture(1)
        val shared = picture(2)
        val gif = picture(3)
        val photoRaw = images(photo, old)
        val sharedRaw = images(shared, old)
        images(gif, recent)
        message("group_msg_table", 1, "u_alice", 1001, old, element(photo, picType = 1000, original = true))
        message("group_msg_table", 2, "u_bob", 1001, old, element(shared, picType = 1000))
        message("c2c_msg_table", 3, "u_carol", 0, old, element(shared, picType = 1000), peer = "u_carol")
        message("group_msg_table", 4, "u_alice", 1001, recent, element(gif, picType = 2000))
        // 纯文字消息：读取时在 SQL 里就被筛掉，不影响结果，但水位照样推进
        message("group_msg_table", 6, "u_bob", 1001, recent, protobuf { out ->
            out.writeUInt64(45001, 99)
            out.writeInt32(45002, 1)
            out.writeString(45101, "hello")
        })

        val first = now - 2 * day
        val result = import(first)
        assertEquals(4, result.pictures)
        assertEquals(mapOf("group_msg_table" to 4L, "c2c_msg_table" to 1L), result.marks)
        assertEquals(4, db.int("SELECT COUNT(*) FROM qq_origins WHERE seen_at = $first"))
        assertEquals(1, db.int("SELECT COUNT(*) FROM qq_origins WHERE pic_type = 1000 AND sent_original = 1"))
        assertEquals(1, db.int("SELECT COUNT(*) FROM qq_origins WHERE pic_type = 2000"))
        QqSourceStatsBuilder(db).rebuild {}

        // 群聊旧图：只有 Alice 那张（Bob 那张私聊里也有，GIF 是最近的）
        assertEquals(setOf(photoRaw), ids(CleanupRule.GroupOld, 3))
        // 按聊天清理只清 3 个月前的：群里的两张旧图（各有预览图与原图），最近的 GIF 不算
        val group = db.qqSourceDao().facetId(0, conversationKey())!!
        val counts = db.qqSourceDao().queryCounts(
            QqScopeSql.counts(QqScopeIds(conversationId = group), setOf(QqContent.IMAGES), includeShared = true, before = CleanupRule.monthsBefore(now, 3)),
        )
        assertEquals(4, counts.removable)
        assertEquals(6, db.qqSourceDao().queryCounts(QqScopeSql.counts(QqScopeIds(conversationId = group), setOf(QqContent.IMAGES), true)).removable)

        // QQ 里删掉 Alice 那条消息，再完整读取一次：那张图成了「聊天记录已删除」
        messages { it.execSQL("DELETE FROM group_msg_table WHERE \"40001\" = 1") }
        // 像旧版本读到的那样没有图片属性：解析规则更新后从头读，再读到的消息补上，没再读到的不动
        db.exec("UPDATE qq_origins SET pic_type = 0, pic_sub_type = 7, sent_original = 0")
        val second = now - day
        assertEquals(3, import(second, reparse = true).pictures)
        db.qqSourceDao().setCompleteReadAt(second)
        assertEquals(1, db.int("SELECT COUNT(*) FROM qq_origins WHERE seen_at < $second"))
        assertEquals(2, db.int("SELECT COUNT(*) FROM qq_origins WHERE seen_at = $second AND pic_type = 1000 AND pic_sub_type = -1"))
        assertEquals(1, db.int("SELECT COUNT(*) FROM qq_origins WHERE seen_at = $second AND pic_type = 2000 AND pic_sub_type = -1"))
        assertEquals(1, db.int("SELECT COUNT(*) FROM qq_origins WHERE seen_at < $second AND pic_type = 0 AND pic_sub_type = 7"))
        assertEquals(setOf(photoRaw), ids(CleanupRule.DeletedChats, 1))

        // 增量读取：只解析新消息，旧消息的读取时间不动
        val fresh = picture(5)
        images(fresh, now)
        message("group_msg_table", 5, "u_bob", 1001, now, element(fresh, picType = 1001))
        val third = now
        val incremental = import(third, startAfter = mapOf("group_msg_table" to 4L, "c2c_msg_table" to 1L))
        assertEquals(1, incremental.pictures)
        assertEquals(mapOf("group_msg_table" to 5L, "c2c_msg_table" to 1L), incremental.marks)
        assertEquals(1, db.int("SELECT COUNT(*) FROM qq_origins WHERE seen_at = $third"))
        assertEquals(3, db.int("SELECT COUNT(*) FROM qq_origins WHERE seen_at = $second"))
        assertTrue(sharedRaw !in ids(CleanupRule.DeletedChats, 0))
    }

    @Test
    fun aCopyOfQqsLiveFilesKeepsWhatIsStillOnlyInTheWal() = runBlocking {
        message("group_msg_table", 1, "u_alice", 1001, now, element(picture(1), picType = 1000))
        // 主库十几 MB：复制要分好几段
        messages { db ->
            db.execSQL("CREATE TABLE padding (b BLOB)")
            repeat(12) { db.execSQL("INSERT INTO padding VALUES (?)", arrayOf(Random(it).nextBytes(1024 * 1024))) }
        }
        // QQ 那边：带 1024 字节的 QQ_NT 文件头，开着 WAL，刚收到的消息还在 WAL 里没回写
        val qq = File(directory.parentFile, "qq-${UUID.randomUUID()}").apply { mkdirs() }
        messages { db ->
            db.rawQuery("PRAGMA journal_mode = WAL", emptyArray()).use { it.moveToFirst() }
            db.execSQL(
                "INSERT INTO group_msg_table VALUES (2, 'u_bob', '', 0, 1001, 0, ?, '', 'bob', 2, ?, NULL)",
                arrayOf(now / 1000, protobuf { out -> out.writeByteArray(40800, element(picture(2), picType = 1000)) }),
            )
            File(qq, "nt_msg.db").writeBytes(qqFileHeader() + File(directory, "nt_msg.db").readBytes())
            File(directory, "nt_msg.db-wal").copyTo(File(qq, "nt_msg.db-wal"))
        }

        val copy = File(directory.parentFile, UUID.randomUUID().toString()).apply { mkdirs() }
        val copies = QqSnapshotCopier(qqFiles(qq), copy, { _, _ -> }).copyAll(Long.MAX_VALUE)

        // 主库去掉文件头后原样复制，WAL 整个复制
        val main = File(qq, "nt_msg.db").readBytes()
        assertArrayEquals(main.copyOfRange(QqCipherHeader.SIZE, main.size), copies.getValue("nt_msg.db").file.readBytes())
        assertArrayEquals(File(qq, "nt_msg.db-wal").readBytes(), File(copy, "nt_msg.db-wal").readBytes())
        assertEquals(header, copies.getValue("nt_msg.db").header)
        val result = QqDatabaseSnapshot(copy, copies).use { QqSourceImporter(db).import(it, account, 1, root, now) { _, _ -> } }
        assertEquals(2, result.pictures)
    }

    @Test
    fun incrementalReadsKeepSourceStatsInStepWithAFullRebuild() = runBlocking {
        val old = now - 100 * day
        val (photo, shared, later, fresh, scanned) = (1..5).map(::picture)
        listOf(photo, shared, later).forEach { images(it, old) }
        images(fresh, now)
        message("group_msg_table", 1, "u_alice", 1001, old, element(photo, picType = 1000))
        message("group_msg_table", 2, "u_bob", 1001, old, element(shared, picType = 1000))
        message("c2c_msg_table", 3, "u_carol", 0, old, element(shared, picType = 1000), peer = "u_carol")
        val first = import(now - 2 * day)
        QqSourceStatsBuilder(db).rebuild {}
        val dao = db.qqSourceDao()
        assertFalse(dao.cacheDirty())

        // 新消息：Alice 改了昵称又发了一张以前的图，新群 1002 里 Dave 发了新图，Bob 发了一张读取时还没下载的图
        message("group_msg_table", 4, "u_alice", 1001, now, element(later, picType = 1000), nickname = "Alice 新昵称")
        message("group_msg_table", 5, "u_dave", 1002, now, element(fresh, picType = 1001))
        message("group_msg_table", 6, "u_bob", 1002, now, element(scanned, picType = 1000))
        val baseline = dao.readBaseline()
        val second = import(now, startAfter = first.marks, link = false)
        assertEquals(setOf(1 to opaqueKey(account.key, "sender", "u_alice")), second.renamed)
        // 改名标的脏在导入时撤掉了：其间扫描入库的图照常由触发器计入
        assertFalse(dao.cacheDirty())
        images(scanned, now)
        dao.linkAfter(baseline)
        assertTrue(QqSourceStatsBuilder(db).applyNew(baseline, second.renamed))
        val incremental = sourceStats()
        assertTrue(incremental.contains("Alice 新昵称"))

        // 与清空后整体重建的结果一致
        QqSourceStatsSql.clearDerived.forEach { db.exec(it) }
        dao.markDirty()
        QqSourceStatsBuilder(db).rebuild {}
        assertEquals(sourceStats(), incremental)
    }

    /** 几个账号从头读的日子错开：完整读取的时间取最早的那次，已经退出的账号不算 */
    @Test
    fun completeReadTimeFollowsTheOldestFullRead() = runBlocking {
        val dao = db.qqSourceDao()
        assertEquals(null, dao.oldestFullRead(listOf("a")))
        listOf("a", "b", "gone").forEach { dao.putAccount(QqSourceAccountEntity(it, it, 1)) }
        dao.putReadMarks(
            listOf(
                QqReadMarkEntity("a", "group_msg_table", 9, fullReadAt = 700), QqReadMarkEntity("a", "c2c_msg_table", 9, fullReadAt = 700),
                QqReadMarkEntity("b", "group_msg_table", 9, fullReadAt = 200), QqReadMarkEntity("gone", "group_msg_table", 9, fullReadAt = 50),
            ),
        )
        assertEquals(200L, dao.oldestFullRead(listOf("a", "b")))
    }

    @Test
    fun picturesAreLinkedByFamilyAndKnownMessagesOnlyRefreshTheirReadTime() = runBlocking {
        // 一张图两个 MD5（45406 与 45424 不同）：两个家族的缓存都关联到这条消息；规范路径一条也不存
        val photo = picture(1)
        val other = picture(2)
        val photoRaw = images(photo, now - day)
        val otherRaw = images(other, now - day)
        val odd = image("chatimg/odd/not_a_cache_name", "chatimg", now - day, 100, 100)
        message("group_msg_table", 1, "u_alice", 1001, now - day, element(photo, picType = 1000, second = other, path = "$root/chatimg/odd/not_a_cache_name"))
        val first = import(now - day)
        assertEquals(QqCachePaths.md5Family(hex(photo)), db.long("SELECT family FROM qq_origins"))
        assertEquals(QqCachePaths.md5Family(hex(other)), db.long("SELECT family FROM qq_origin_families"))
        // 推不出家族键的路径另记
        assertEquals(1, db.int("SELECT COUNT(*) FROM qq_origin_paths"))
        assertEquals(5, db.int("SELECT COUNT(*) FROM image_qq_origins"))
        assertTrue(listOf(photoRaw, otherRaw, odd).all { db.int("SELECT COUNT(*) FROM image_qq_origins WHERE image_id = $it") == 1 })

        // 已有的消息只更新读取时间，不再补登记：删掉另记的家族后从头再读，它还是不在；解析规则更新后从头读时补上
        db.exec("DELETE FROM qq_origin_families")
        val again = import(now)
        assertEquals(0, db.int("SELECT COUNT(*) FROM qq_origin_families"))
        assertEquals(1, db.int("SELECT COUNT(*) FROM qq_origins WHERE seen_at = $now"))
        assertTrue(again.renamed.isEmpty() && first.renamed.isEmpty())
        importWith(now + 1, reparse = true)
        assertEquals(1, db.int("SELECT COUNT(*) FROM qq_origin_families"))
    }

    @Test
    fun autoArchiveCatchesNewPicturesOfListedChats() = runBlocking {
        val first = picture(1)
        images(first, now - 30 * day)
        message("group_msg_table", 1, "u_alice", 1001, now - 30 * day, element(first, picType = 1000))
        import(now - day)
        QqSourceStatsBuilder(db).rebuild {}
        val sources = db.qqSourceDao()
        sources.addAutoArchive(QqAutoArchiveEntity(conversationKey(), "", "群", now))
        val archive = ArchiveManager(db, testSettings.repository, testSettings.scope)

        // 这张图的原图与预览图
        assertEquals(2, archive.applyAutoArchive())
        // 新消息里的图读进来后也自动归档；已经归档的不再算
        val second = picture(2)
        images(second, now)
        message("group_msg_table", 2, "u_bob", 1001, now, element(second, picType = 1000))
        import(now, startAfter = mapOf("group_msg_table" to 1L))
        QqSourceStatsBuilder(db).rebuild {}
        assertEquals(2, archive.applyAutoArchive())
        assertEquals(0, db.int("SELECT COUNT(*) FROM images WHERE is_protected = 0"))
    }

    @Test
    fun previewsOfSelfSentPicturesFollowTheirOriginal() = runBlocking {
        val sent = now - 30 * day
        // 自己发的图：消息里记的是原图的 MD5；预览按它自己内容的 MD5 命名，按 MD5 关联不上
        val photo = picture(1)
        val raw = image(QqCachePaths.relativePaths(hex(photo))[1], "chatraw", sent, 1000, 750)
        val previewBytes = ByteArray(4096) { (it * 7).toByte() }
        val previewPath = QqCachePaths.relativePaths(md5Of(previewBytes))[0]
        val preview = image(previewPath, "chatimg", sent + 300, 720, 540)
        // 同一时刻收到的别人的图（原图和 QQ 显示用的预览），和一张文件名与内容对不上的 chatimg：都不能被当成预览
        val received = picture(2)
        image(QqCachePaths.relativePaths(hex(received))[1], "chatraw", sent + 100, 1000, 750)
        image(QqCachePaths.relativePaths(hex(received))[0], "chatimg", sent + 200, 720, 540)
        val strangerPath = QqCachePaths.relativePaths(hex(picture(3)))[0]
        val stranger = image(strangerPath, "chatimg", sent + 500, 720, 540)
        message("group_msg_table", 1, account.uid, 1001, sent, element(photo, picType = 1000))
        message("group_msg_table", 2, "u_alice", 1001, sent, element(received, picType = 1000))
        val read = now - day
        import(read)

        // 这张图按消息 MD5 命名的预览图（QQ 显示用的）：不算，也不用读
        val shown = image(QqCachePaths.relativePaths(hex(photo))[0], "chatimg", sent + 400, 720, 540)
        val contents = mapOf("$root/$previewPath" to previewBytes, "$root/$strangerPath" to ByteArray(4096) { 1 })
        val opened = mutableListOf<String>()
        val linker = QqSentPreviewLinker(db) { path -> opened += path; contents[path]?.inputStream() }
        assertEquals(1, linker.link(listOf(opaqueKey(account.key, "sender", account.uid))))
        // 只读没关联任何消息的：关联得上消息的 chatimg（QQ 显示用的）不用读
        assertEquals(setOf("$root/$previewPath", "$root/$strangerPath"), opened.toSet())
        assertEquals(1, db.int("SELECT COUNT(*) FROM image_qq_origins WHERE image_id = $preview"))
        assertEquals(0, db.int("SELECT COUNT(*) FROM image_qq_origins WHERE image_id = $stranger"))
        assertEquals(
            db.int("SELECT COUNT(*) FROM image_qq_origins l JOIN image_qq_origins r ON r.origin_id = l.origin_id WHERE l.image_id = $preview AND r.image_id = $raw"),
            1,
        )
        // 图库里并进原图那一家（不再多出一张），「发送图片缓存」只列它
        assertEquals(db.long("SELECT variant_group FROM images WHERE id = $raw"), db.long("SELECT variant_group FROM images WHERE id = $preview"))
        assertEquals(1, db.int("SELECT variant_hidden FROM images WHERE id = $preview"))
        assertEquals(setOf(preview), ids(CleanupRule.SentPreviews, 0))
        assertTrue(shown !in ids(CleanupRule.SentPreviews, 0))
        // 消息还在：预览不算「聊天记录已删除」；对不上的那张照算
        db.qqSourceDao().setCompleteReadAt(read)
        val deleted = ids(CleanupRule.DeletedChats, 0)
        assertTrue(preview !in deleted && raw !in deleted)
        assertTrue(stranger in deleted)
        // 再读一次不会重复核对
        opened.clear()
        assertEquals(0, linker.link(listOf(opaqueKey(account.key, "sender", account.uid))))
        assertTrue(opened.isEmpty())
        // 预览被重新入库（家族键按路径重算）后，扫描结束时并回原图那一家
        db.exec("UPDATE images SET variant_group = ${QqCachePaths.familyKey("$root/$previewPath")} WHERE id = $preview")
        QqSentPreviewLinker.mergeFamilies(db)
        assertEquals(db.long("SELECT variant_group FROM images WHERE id = $raw"), db.long("SELECT variant_group FROM images WHERE id = $preview"))
    }

    // ---- 只读副本 ----

    private fun messages(block: (SQLiteDatabase) -> Unit) {
        val key = header.password(account.uid)
        val hook = object : SQLiteDatabaseHook {
            override fun preKey(connection: SQLiteConnection) = Unit
            override fun postKey(connection: SQLiteConnection) {
                listOf(
                    "PRAGMA cipher_page_size = 4096",
                    "PRAGMA kdf_iter = 4000",
                    "PRAGMA cipher_hmac_algorithm = ${header.hmac}",
                    "PRAGMA cipher_kdf_algorithm = ${header.kdf}",
                ).forEach { connection.execute(it, emptyArray(), null) }
            }
        }
        SQLiteDatabase.openDatabase(
            File(directory, "nt_msg.db").path, key, null,
            SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY, null, hook,
        ).use(block)
    }

    /** QQ 数据库前 1024 字节：「QQ_NT DB」+ 长度 + protobuf（2 = random，4 = HMAC 算法） */
    private fun qqFileHeader(): ByteArray {
        val payload = protobuf { out ->
            out.writeString(2, header.random)
            out.writeString(4, header.hmac)
        }
        val bytes = ByteArray(QqCipherHeader.SIZE)
        "QQ_NT DB".toByteArray().copyInto(bytes)
        ByteBuffer.wrap(bytes, 8, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(payload.size)
        payload.copyInto(bytes, 12)
        return bytes
    }

    /** 把 [dir] 里的文件当成 QQ 的数据库（QQ 没在运行），像 Root 侧那样传回只读的文件描述符 */
    private fun qqFiles(dir: File) = object : QqSnapshotCopier.Source {
        override suspend fun states() = dir.listFiles().orEmpty().associate { file ->
            val stat = Os.stat(file.path)
            file.name to QqSnapshotCopier.FileState(stat.st_size, "${stat.st_size}|${stat.st_ino}|${stat.st_mtime}")
        }

        override suspend fun open(name: String): InputStream =
            ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.open(File(dir, name), ParcelFileDescriptor.MODE_READ_ONLY))

        override suspend fun pin(name: String) = QqReadAccess.PIN_NOT_NEEDED
        override suspend fun unpin(handle: Int) = Unit
    }

    /** 读取一次；[link] 时像读取结束那样把来源与已入库的图片关联起来 */
    private suspend fun import(readStart: Long, startAfter: Map<String, Long> = emptyMap(), link: Boolean = true, reparse: Boolean = false): QqImportResult =
        importWith(readStart, startAfter, reparse).also { if (link) db.qqSourceDao().reconcileLinks() }

    private suspend fun importWith(readStart: Long, startAfter: Map<String, Long> = emptyMap(), reparse: Boolean = false): QqImportResult {
        val snapshot = QqDatabaseSnapshot(directory, mapOf("nt_msg.db" to QqCopiedDatabase(File(directory, "nt_msg.db"), header)))
        return QqSourceImporter(db).import(snapshot, account, 1, root, readStart, startAfter, reparse) { _, _ -> }
    }

    private fun message(
        table: String, id: Long, sender: String, group: Long, time: Long, vararg elements: ByteArray,
        peer: String = "", nickname: String = sender.removePrefix("u_"),
    ) {
        val content = protobuf { out -> elements.forEach { out.writeByteArray(40800, it) } }
        messages {
            it.execSQL(
                "INSERT INTO $table VALUES (?, ?, ?, 0, ?, 0, ?, '', ?, 2, ?, NULL)",
                arrayOf(id, sender, peer, group, time / 1000, nickname, content),
            )
        }
    }

    /** 来源统计的全部结果（分类按键、搜索文本按词比较，与分类 id 的分配顺序无关） */
    private fun sourceStats(): String {
        val keys = mutableMapOf<Long, String>()
        val facets = db.query("SELECT id, kind, `key`, name, search_text, chat_type, image_count, image_bytes, thumb_count, thumb_bytes, latest_time FROM qq_source_facets", emptyArray()).use { c ->
            buildList {
                while (c.moveToNext()) {
                    keys[c.getLong(0)] = "${c.getInt(1)}:${c.getString(2)}"
                    val words = c.getString(4).split(' ', ',').filter { it.isNotEmpty() }.sorted()
                    add("${keys[c.getLong(0)]} ${c.getString(3)} $words ${(5..10).map { c.getLong(it) }}")
                }
            }.sorted()
        }
        val contexts = db.query("SELECT image_id, conversation_id, sender_id FROM qq_image_contexts", emptyArray()).use { c ->
            buildList { while (c.moveToNext()) add("${c.getLong(0)} ${keys[c.getLong(1)]} ${keys[c.getLong(2)]}") }.sorted()
        }
        val members = db.query("SELECT conversation_id, sender_id, card, latest_time FROM qq_source_members", emptyArray()).use { c ->
            buildList { while (c.moveToNext()) add("${keys[c.getLong(0)]} ${keys[c.getLong(1)]} ${c.getString(2)} ${c.getLong(3)}") }.sorted()
        }
        val cache = db.query("SELECT image_count, image_bytes, thumb_count, thumb_bytes, dirty FROM qq_source_cache", emptyArray()).use { c ->
            c.moveToFirst(); (0..4).map { c.getLong(it) }
        }
        return listOf(facets, contexts, members, cache).joinToString("\n")
    }

    // ---- 图片与消息内容 ----

    private fun picture(n: Int) = ByteArray(16) { (n * 31 + it).toByte() }

    private fun hex(md5: ByteArray) = md5.joinToString("") { "%02x".format(it) }

    private fun element(md5: ByteArray, picType: Int, original: Boolean = false, second: ByteArray? = null, path: String? = null) = protobuf { out ->
        out.writeUInt64(45001, md5[0].toLong() and 0xff)
        out.writeInt32(45002, 2)
        out.writeByteArray(45406, md5)
        second?.let { out.writeByteArray(45424, it) }
        path?.let { out.writeString(45403, it) }
        out.writeInt32(QqPictureCodec.PIC_TYPE_FIELD, picType)
        if (original) out.writeInt32(QqPictureCodec.ORIGINAL_FIELD, 1)
    }

    /** 这张图的预览图与原图入库，返回原图（整张图的代表）的 id */
    private suspend fun images(md5: ByteArray, mtime: Long): Long {
        val (img, raw) = QqCachePaths.relativePaths(hex(md5)).map { "$root/$it" }
        val ids = listOf(raw to 2_000_000L, img to 200_000L).map { (path, size) ->
            db.imageDao().insert(imageRow(path, if (path == raw) "chatraw" else "chatimg", size, mtime, width = 1000, height = 800))
        }
        return ids.first()
    }

    /** 单个缓存文件入库，返回 id */
    private suspend fun image(relative: String, type: String, mtime: Long, width: Int, height: Int): Long {
        return db.imageDao().insert(imageRow("$root/$relative", type, 100_000, mtime, width = width, height = height))
    }

    private fun md5Of(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }

    private suspend fun ids(rule: CleanupRule, option: Int): Set<Long> =
        db.cleanupRuleDao().ids(RuleSql.ids(rule.where(option, now))).toSet()

    private fun conversationKey() = opaqueKey(account.key, "conversation", "2", "1001")

}
