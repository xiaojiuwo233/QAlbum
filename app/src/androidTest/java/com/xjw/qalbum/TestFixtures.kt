package com.xjw.qalbum

import android.content.Context
import android.graphics.Bitmap
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.test.core.app.ApplicationProvider
import com.google.protobuf.CodedOutputStream
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.dao.QqReadBaseline
import com.xjw.qalbum.data.db.entity.ImageEntity
import com.xjw.qalbum.data.db.entity.QqOriginEntity
import com.xjw.qalbum.data.db.entity.QqOriginFamilyEntity
import com.xjw.qalbum.data.db.entity.QqOriginPathEntity
import com.xjw.qalbum.data.db.entity.QqSourceAccountEntity
import com.xjw.qalbum.data.db.entity.QqSourceFacetEntity
import com.xjw.qalbum.data.paging.ids
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.qq.QqCachePaths
import com.xjw.qalbum.qq.QqSourceStatsBuilder
import com.xjw.qalbum.qq.messageKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.rules.ExternalResource
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

// 设备测试共用的数据与工具，单元测试另有一份

/** QQ 默认的图片缓存目录 */
const val CHATPIC = SettingsRepository.DEFAULT_CHATPIC_PATH

/** 测试来源使用的账号 */
const val ACCOUNT = "account"

val appContext: Context get() = ApplicationProvider.getApplicationContext()

/** 第 [n] 张测试图的 MD5 */
fun md5(n: Int): String = "%032x".format(n)

/** 一张图在 chatimg、chatraw、chatthumb、chatthumb（_hd）下的缓存路径 */
fun familyPaths(md5: String, root: String = CHATPIC): List<String> = QqCachePaths.relativePaths(md5).map { "$root/$it" }

/** 一行图片记录，家族键按路径推出，时间都同 [mtime] */
fun imageRow(
    path: String,
    sourceType: String,
    size: Long = 100,
    mtime: Long = 1_000,
    status: String = if (sourceType == "chatthumb") "thumbnail_trash" else "active",
    width: Int = 1,
    height: Int = 1,
    mime: String = "image/jpeg",
    animated: Boolean = false,
    archived: Boolean = false,
    optimized: Int = 0,
    variantGroup: Long? = QqCachePaths.familyKey(path),
) = ImageEntity(
    path = path, sourceType = sourceType, variantGroup = variantGroup, size = size, mtime = mtime,
    firstSeen = mtime, lastSeen = mtime, mime = mime, width = width, height = height, isAnimated = animated, status = status,
    isArchived = archived, optimized = optimized,
)

/** 一条聊天来源，见 [qqOrigin] */
class TestOrigin(
    val id: String, val md5: String?, val conversation: String, val sender: String, val time: Long, val chatType: Int, val senderName: String,
    val conversationName: String, val others: List<String>, val paths: List<String>, val picType: Int, val picSubType: Int, val seenAt: Long,
)

/** [sender] 在 [conversation] 里发的 [md5] 那张图；[others] 是消息另记的 MD5，[paths] 是另记的路径 */
fun qqOrigin(
    id: String,
    md5: String?,
    conversation: String = "group",
    sender: String = "sender",
    time: Long = 1_000,
    chatType: Int = 2,
    senderName: String = sender,
    conversationName: String = conversation,
    others: List<String> = emptyList(),
    paths: List<String> = emptyList(),
    picType: Int = 0,
    picSubType: Int = -1,
    seenAt: Long = 0,
) = TestOrigin(id, md5, conversation, sender, time, chatType, senderName, conversationName, others, paths, picType, picSubType, seenAt)

/** 写入来源，账号、会话与发送人不存在时先建。已入库的图片由 [linkSources] 补上 */
suspend fun AppDatabase.addOrigins(vararg origins: TestOrigin) = withTransaction {
    val sources = qqSourceDao()
    sources.putAccount(QqSourceAccountEntity(ACCOUNT, "账号", 1_000))
    suspend fun facet(kind: Int, key: String, name: String, chatType: Int) = sources.facetId(kind, key)
        ?: sources.addFacet(QqSourceFacetEntity(kind = kind, key = key, name = name, accountKey = ACCOUNT, chatType = chatType))
    for (origin in origins) {
        val key = messageKey(origin.id)
        sources.insertOrigins(listOf(QqOriginEntity(
            messageKey = key, conversationId = facet(0, origin.conversation, origin.conversationName, origin.chatType),
            senderId = facet(1, origin.sender, origin.senderName, 0), chatType = origin.chatType, messageTime = origin.time, seenAt = origin.seenAt,
            picType = origin.picType, picSubType = origin.picSubType, family = origin.md5?.let(QqCachePaths::md5Family),
        )))
        val id = sources.originIds(listOf(key)).single().id
        sources.insertFamilies(origin.others.map { QqOriginFamilyEntity(QqCachePaths.md5Family(it)!!, id) })
        sources.insertPaths(origin.paths.map { QqOriginPathEntity(it, id) })
    }
}

/** 给已入库的图片补上全部来源并算好统计 */
suspend fun AppDatabase.linkSources() = QqSourceStatsBuilder(this).update(QqReadBaseline.START)

fun AppDatabase.exec(sql: String, vararg args: Any) = openHelper.writableDatabase.execSQL(sql, args)

/** 查询结果第一行第一列 */
fun AppDatabase.long(sql: String, vararg args: Any): Long = query(sql, args).use { it.moveToFirst(); it.getLong(0) }

fun AppDatabase.int(sql: String, vararg args: Any): Int = long(sql, *args).toInt()

/** 网格清单的 id，按显示顺序 */
suspend fun AppDatabase.gridIds(query: SupportSQLiteQuery): List<Long> = ids(query)

/** 查询结果的第一列 */
fun AppDatabase.longs(sql: String, vararg args: Any): List<Long> = query(sql, args).use { c ->
    buildList { while (c.moveToNext()) add(c.getLong(0)) }
}

/** 每个测试一个空数据库，给了 [name] 时建在磁盘上，测完删除 */
class TestDatabase(private val name: String? = null) : ExternalResource() {
    lateinit var db: AppDatabase
        private set

    override fun before() {
        val builder = if (name == null) {
            Room.inMemoryDatabaseBuilder(appContext, AppDatabase::class.java)
        } else {
            appContext.deleteDatabase(name)
            Room.databaseBuilder(appContext, AppDatabase::class.java, name)
        }
        db = builder.addCallback(AppDatabase.creationCallback).build()
    }

    override fun after() {
        db.close()
        name?.let(appContext::deleteDatabase)
    }
}

/** 测试用的设置，存在临时文件里，测完删除 */
class TestSettings : ExternalResource() {
    /** 应用范围的协程也用它，测完取消 */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val file = File(appContext.cacheDir, "settings-${UUID.randomUUID()}.preferences_pb")
    val repository = SettingsRepository(appContext, scope, PreferenceDataStoreFactory.create(scope = scope) { file })

    override fun after() {
        scope.cancel()
        file.delete()
    }
}

/** 纯色 JPEG */
fun solidJpeg(width: Int, height: Int): ByteArray {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF3366CC.toInt()) }
    return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray().also { bitmap.recycle() }
}

fun protobuf(block: (CodedOutputStream) -> Unit): ByteArray {
    val bytes = ByteArrayOutputStream()
    val out = CodedOutputStream.newInstance(bytes)
    block(out)
    out.flush()
    return bytes.toByteArray()
}
