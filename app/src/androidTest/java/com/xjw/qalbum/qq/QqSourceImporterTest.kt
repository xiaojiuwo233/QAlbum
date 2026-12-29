package com.xjw.qalbum.qq

import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xjw.qalbum.CHATPIC
import com.xjw.qalbum.TestDatabase
import com.xjw.qalbum.TestSettings
import com.xjw.qalbum.appContext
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
import com.xjw.qalbum.linkSources
import com.xjw.qalbum.long
import com.xjw.qalbum.protobuf
import com.xjw.qalbum.service.cleanup.ArchiveManager
import com.xjw.qalbum.service.cleanup.rules.CleanupRule
import com.xjw.qalbum.service.cleanup.rules.RuleSql
import kotlinx.coroutines.flow.first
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

/** 读取聊天来源的全过程：从复制加密的 QQ 数据库，到关联、统计、按聊天的规则与自动归档 */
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
        // 纯文字消息被跳过，读取位置照样前进
        message("group_msg_table", 6, "u_bob", 1001, recent, protobuf { out ->
            out.writeUInt64(45001, 99)
            out.writeInt32(45002, 1)
            out.writeString(45101, "hello")
        })

        val first = now - 2 * day
        val result = import(first)
        assertEquals(4, result.pictures)
        assertEquals(mapOf("group_msg_table" to 4L, "c2c_msg_table" to 1L), result.marks.mapValues { it.value.maxRowid })
        assertEquals(4, db.int("SELECT COUNT(*) FROM qq_origins WHERE seen_at = $first"))
        assertEquals(1, db.int("SELECT COUNT(*) FROM qq_origins WHERE pic_type = 1000 AND sent_original = 1"))
        assertEquals(1, db.int("SELECT COUNT(*) FROM qq_origins WHERE pic_type = 2000"))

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
        // 没有图片属性的旧来源，解析规则更新后从头读时补上
        db.exec("UPDATE qq_origins SET pic_type = 0, pic_sub_type = 7, sent_original = 0")
        val second = now - day
        val reread = import(second, reparse = true)
        assertEquals(3, reread.pictures)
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
        val incremental = import(third, readMarks = reread.marks)
        assertEquals(1, incremental.pictures)
        assertEquals(mapOf("group_msg_table" to 5L, "c2c_msg_table" to 1L), incremental.marks.mapValues { it.value.maxRowid })
        assertEquals(1, db.int("SELECT COUNT(*) FROM qq_origins WHERE seen_at = $third"))
        assertEquals(3, db.int("SELECT COUNT(*) FROM qq_origins WHERE seen_at = $second"))
        assertTrue(sharedRaw !in ids(CleanupRule.DeletedChats, 0))
    }

    @Test
    fun receivedOriginalsBelowTheSendersHighRowidAreLinkedOnceOnRefresh() = runBlocking {
        val table = "group_msg_table"
        val high = 7_800_000_000_000_000_000L
        val full = now + 567
        message(table, 1, account.uid, 1001, now - day, element(picture(1), picType = 1000))
        messages { it.execSQL("UPDATE $table SET rowid = $high") }
        val first = import(full)
        val photo = picture(2)
        val raw = images(photo, now)
        // 这张图和完整读取在同一秒，但后来才入库，行号还比自己的旧消息小
        message(table, 2, "u_alice", 1001, now, element(photo, picType = 1000, original = true))
        messages { it.execSQL("UPDATE $table SET rowid = 200 WHERE [40001] = 2") }
        // 这条在完整读取之前发出，之后才同步到手机
        message(table, 4, "u_bob", 1001, now - day / 2, element(picture(4), picType = 1000))
        messages { it.execSQL("UPDATE $table SET rowid = 100 WHERE [40001] = 4") }
        val baseline = db.qqSourceDao().readBaseline()
        val refresh = importWith(full + 1000, readMarks = first.marks)
        QqSourceStatsBuilder(db).update(baseline)
        assertEquals(2, refresh.pictures)
        assertEquals(first.marks, refresh.marks)
        val origin = db.qqSourceDao().observeImageOrigins(raw).first().single()
        assertTrue(origin.sentOriginal)
        assertEquals("alice", origin.senderName)
        assertEquals(1, db.int("SELECT COUNT(*) FROM qq_image_contexts WHERE image_id = $raw"))

        // 时间窗口会重叠；同时补进一条时间较早但行号更大的消息，不能漏也不能把原图算两次
        message(table, 3, "u_bob", 1001, now - day, element(picture(3), picType = 1000))
        val next = import(full + 2000, readMarks = refresh.marks)
        assertEquals(1, next.pictures)
        assertEquals(QqReadMarkEntity(account.key, table, high + 1, full), next.marks[table])
        assertEquals(0, import(full + 3000, readMarks = next.marks).pictures)
        assertEquals(4, db.int("SELECT COUNT(*) FROM qq_origins"))
        assertEquals(1, db.qqSourceDao().observeImageOrigins(raw).first().single().messageCount)
    }

    @Test
    fun aCopyOfQqsLiveFilesKeepsWhatIsStillOnlyInTheWal() = runBlocking {
        message("group_msg_table", 1, "u_alice", 1001, now, element(picture(1), picType = 1000))
        // 主库十几 MB：复制要分好几段
        messages { db ->
            db.execSQL("CREATE TABLE padding (b BLOB)")
            repeat(12) { db.execSQL("INSERT INTO padding VALUES (?)", arrayOf(Random(it).nextBytes(1024 * 1024))) }
        }
        // 带 1024 字节 QQ 文件头的原文件，刚收到的消息还在 WAL 里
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
    fun incrementalReadsKeepSourceStatsInStepWithARecount() = runBlocking {
        val old = now - 100 * day
        val (photo, shared, later, fresh, scanned) = (1..5).map(::picture)
        listOf(photo, shared, later).forEach { images(it, old) }
        images(fresh, now)
        message("group_msg_table", 1, "u_alice", 1001, old, element(photo, picType = 1000), card = "旧名片")
        message("group_msg_table", 2, "u_bob", 1001, old, element(shared, picType = 1000), card = "小波")
        message("c2c_msg_table", 3, "u_carol", 0, old, element(shared, picType = 1000), peer = "u_carol")
        val first = import(now - 2 * day)
        val dao = db.qqSourceDao()
        assertFalse(dao.cacheDirty())

        // 新消息：Alice 改了昵称与群名片，新群里有新发送人，还有一张没下载的图
        message("group_msg_table", 4, "u_alice", 1001, now, element(later, picType = 1000), nickname = "Alice 新昵称", card = "新名片")
        message("group_msg_table", 5, "u_dave", 1002, now, element(fresh, picType = 1001))
        message("group_msg_table", 6, "u_bob", 1002, now, element(scanned, picType = 1000))
        val baseline = dao.readBaseline()
        importWith(now, readMarks = first.marks)
        images(scanned, now)
        QqSourceStatsBuilder(db).update(baseline)
        assertFalse(dao.cacheDirty())
        val incremental = sourceStats()

        // 名称与群名片以最近的为准，发送人按两者都能搜到
        suspend fun search(text: String) = dao.observeFacets(1, -1, text, 0).first().map { it.name }
        assertEquals(listOf("Alice 新昵称"), search("alice"))
        assertEquals(listOf("Alice 新昵称"), search("新名片"))
        assertEquals(emptyList<String>(), search("旧名片"))
        assertEquals(listOf("bob"), search("小波"))
        val group = dao.facetId(0, conversationKey())!!
        assertEquals(setOf("新名片", "小波"), dao.observeConversationMembers(group).first().map { it.name }.toSet())

        // 与从头重算的结果一致
        db.exec("DELETE FROM qq_image_contexts")
        dao.markDirty()
        db.linkSources()
        assertEquals(sourceStats(), incremental)
    }

    /** 几个账号从头读的时间不同时取最早的，已退出的账号不算 */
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
        // 一张图有两个 MD5，两个家族的缓存都关联到这条消息
        val photo = picture(1)
        val other = picture(2)
        val photoRaw = images(photo, now - day)
        val otherRaw = images(other, now - day)
        val odd = image("chatimg/odd/not_a_cache_name", "chatimg", now - day, 100, 100)
        message("group_msg_table", 1, "u_alice", 1001, now - day, element(photo, picType = 1000, second = other, path = "$root/chatimg/odd/not_a_cache_name"))
        import(now - day)
        assertEquals(QqCachePaths.md5Family(hex(photo)), db.long("SELECT family FROM qq_origins"))
        assertEquals(QqCachePaths.md5Family(hex(other)), db.long("SELECT family FROM qq_origin_families"))
        // 推不出家族键的路径另记
        assertEquals(1, db.int("SELECT COUNT(*) FROM qq_origin_paths"))
        assertEquals(5, db.int("SELECT COUNT(*) FROM qq_image_contexts"))
        for (id in listOf(photoRaw, otherRaw, odd)) assertEquals(1, db.qqSourceDao().observeImageOrigins(id).first().single().messageCount)

        // 以前读过的消息不再补登记，解析规则更新后才补上
        db.exec("DELETE FROM qq_origin_families")
        import(now)
        assertEquals(0, db.int("SELECT COUNT(*) FROM qq_origin_families"))
        assertEquals(1, db.int("SELECT COUNT(*) FROM qq_origins WHERE seen_at = $now"))
        importWith(now + 1, reparse = true)
        assertEquals(1, db.int("SELECT COUNT(*) FROM qq_origin_families"))
    }

    @Test
    fun autoArchiveCatchesNewPicturesOfListedChats() = runBlocking {
        val first = picture(1)
        images(first, now - 30 * day)
        message("group_msg_table", 1, "u_alice", 1001, now - 30 * day, element(first, picType = 1000))
        val initial = import(now - day)
        val sources = db.qqSourceDao()
        sources.addAutoArchive(QqAutoArchiveEntity(conversationKey(), "", "群", now))
        val archive = ArchiveManager(db, testSettings.repository, testSettings.scope)

        // 这张图的原图与预览图
        assertEquals(2, archive.applyAutoArchive())
        // 新消息里的图读进来后也自动归档；已经归档的不再算
        val second = picture(2)
        images(second, now)
        message("group_msg_table", 2, "u_bob", 1001, now, element(second, picType = 1000))
        import(now, readMarks = initial.marks)
        assertEquals(2, archive.applyAutoArchive())
        assertEquals(0, db.int("SELECT COUNT(*) FROM images WHERE is_protected = 0"))
    }

    @Test
    fun previewsOfSelfSentPicturesFollowTheirOriginal() = runBlocking {
        val sent = now - 30 * day
        // 自己发的图：预览按它自己内容的 MD5 命名，关联不上
        val photo = picture(1)
        val raw = image(QqCachePaths.relativePaths(hex(photo))[1], "chatraw", sent, 1000, 750)
        val previewBytes = ByteArray(4096) { (it * 7).toByte() }
        val previewPath = QqCachePaths.relativePaths(md5Of(previewBytes))[0]
        val preview = image(previewPath, "chatimg", sent + 300, 720, 540)
        // 同时收到的别人的图，以及文件名与内容对不上的，都不能当成预览
        val received = picture(2)
        image(QqCachePaths.relativePaths(hex(received))[1], "chatraw", sent + 100, 1000, 750)
        image(QqCachePaths.relativePaths(hex(received))[0], "chatimg", sent + 200, 720, 540)
        val strangerPath = QqCachePaths.relativePaths(hex(picture(3)))[0]
        val stranger = image(strangerPath, "chatimg", sent + 500, 720, 540)
        message("group_msg_table", 1, account.uid, 1001, sent, element(photo, picType = 1000))
        message("group_msg_table", 2, "u_alice", 1001, sent, element(received, picType = 1000))
        val read = now - day
        import(read)

        // 按消息 MD5 命名的预览图，不用核对
        val shown = image(QqCachePaths.relativePaths(hex(photo))[0], "chatimg", sent + 400, 720, 540)
        // 第一次读不了，下次再核对
        val laterBytes = ByteArray(2048) { (it * 3).toByte() }
        val laterPath = QqCachePaths.relativePaths(md5Of(laterBytes))[0]
        val later = image(laterPath, "chatimg", sent + 600, 720, 540)
        val contents = mutableMapOf("$root/$previewPath" to previewBytes, "$root/$strangerPath" to ByteArray(4096) { 1 })
        val opened = mutableListOf<String>()
        val self = db.qqSourceDao().facetId(1, opaqueKey(account.key, "sender", account.uid))!!
        val linker = QqSentPreviewLinker(db) { path -> opened += path; contents[path]?.inputStream() }
        assertEquals(1, linker.link(listOf(self)))
        // 只核对没关联任何消息的
        assertEquals(setOf("$root/$previewPath", "$root/$strangerPath", "$root/$laterPath"), opened.toSet())
        assertEquals(1, db.int("SELECT COUNT(*) FROM qq_image_contexts WHERE image_id = $preview"))
        assertEquals(0, db.int("SELECT COUNT(*) FROM qq_image_contexts WHERE image_id = $stranger"))
        // 并进原图那一家
        assertEquals(db.long("SELECT variant_group FROM images WHERE id = $raw"), db.long("SELECT variant_group FROM images WHERE id = $preview"))
        assertEquals(1, db.int("SELECT variant_hidden FROM images WHERE id = $preview"))
        assertEquals(setOf(preview), ids(CleanupRule.SentPreviews, 0))
        assertTrue(shown !in ids(CleanupRule.SentPreviews, 0))
        // 消息还在：预览不算「聊天记录已删除」；对不上的那张照算
        db.qqSourceDao().setCompleteReadAt(read)
        val deleted = ids(CleanupRule.DeletedChats, 0)
        assertTrue(preview !in deleted && raw !in deleted)
        assertTrue(stranger in deleted)
        // 核对过的不再重复
        contents["$root/$laterPath"] = laterBytes
        opened.clear()
        assertEquals(1, linker.link(listOf(self)))
        assertEquals(listOf("$root/$laterPath"), opened)
        assertEquals(setOf(preview, later), ids(CleanupRule.SentPreviews, 0))
        assertEquals(0, linker.link(listOf(self)))
        // 预览重新入库后，扫描结束时并回原图那一家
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

    /** QQ 数据库开头 1024 字节：「QQ_NT DB」、长度与参数 */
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

    /** 把 [dir] 里的文件当成 QQ 的数据库，QQ 没有在运行 */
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

    /** 读取后给已入库的图片补上来源 */
    private suspend fun import(readStart: Long, readMarks: Map<String, QqReadMarkEntity> = emptyMap(), reparse: Boolean = false): QqImportResult =
        importWith(readStart, readMarks, reparse).also { db.linkSources() }

    private suspend fun importWith(readStart: Long, readMarks: Map<String, QqReadMarkEntity> = emptyMap(), reparse: Boolean = false): QqImportResult {
        val snapshot = QqDatabaseSnapshot(directory, mapOf("nt_msg.db" to QqCopiedDatabase(File(directory, "nt_msg.db"), header)))
        return QqSourceImporter(db).import(snapshot, account, 1, root, readStart, readMarks, reparse) { _, _ -> }
    }

    private fun message(
        table: String, id: Long, sender: String, group: Long, time: Long, vararg elements: ByteArray,
        peer: String = "", nickname: String = sender.removePrefix("u_"), card: String = "",
    ) {
        val content = protobuf { out -> elements.forEach { out.writeByteArray(40800, it) } }
        messages {
            it.execSQL(
                "INSERT INTO $table VALUES (?, ?, ?, 0, ?, 0, ?, ?, ?, 2, ?, NULL)",
                arrayOf(id, sender, peer, group, time / 1000, card, nickname, content),
            )
        }
    }

    /** 分类、投影与汇总 */
    private fun sourceStats(): String = listOf(
        "SELECT id, name, image_count, image_bytes, thumb_count, thumb_bytes, latest_time FROM qq_source_facets ORDER BY id",
        "SELECT image_id, conversation_id, sender_id FROM qq_image_contexts ORDER BY 1, 2, 3",
        "SELECT image_count, image_bytes, thumb_count, thumb_bytes, dirty FROM qq_source_cache",
    ).joinToString("\n") { sql ->
        db.query(sql, null).use { c -> buildList { while (c.moveToNext()) add((0 until c.columnCount).map { c.getString(it) }) } }.toString()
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

    /** 预览图与原图入库，返回原图的 id */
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
