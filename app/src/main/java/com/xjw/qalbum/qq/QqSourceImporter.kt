package com.xjw.qalbum.qq

import androidx.room.withTransaction
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.entity.QqOriginEntity
import com.xjw.qalbum.data.db.entity.QqOriginFamilyEntity
import com.xjw.qalbum.data.db.entity.QqOriginPathEntity
import com.xjw.qalbum.data.db.entity.QqReadMarkEntity
import com.xjw.qalbum.data.db.entity.QqSourceAccountEntity
import com.xjw.qalbum.data.db.entity.QqSourceFacetEntity
import com.xjw.qalbum.data.db.entity.QqSourceMemberEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import net.zetetic.database.sqlcipher.SQLiteDatabase
import timber.log.Timber

/** [pictures] 完整读取时是全部图片来源，增量读取时只计新增的。[marks] 不包含没读完的表，下次从头读 */
internal data class QqImportResult(
    val pictures: Int,
    val skipped: Int,
    val unreadable: Int,
    val incompleteTables: Int,
    val marks: Map<String, QqReadMarkEntity> = emptyMap(),
)
internal data class QqPerson(val uid: String, val nickname: String, val remark: String, val card: String = "") {
    val displayName: String get() = when {
        nickname.isNotBlank() && remark.isNotBlank() && nickname != remark -> "$nickname ($remark)"
        nickname.isNotBlank() -> nickname
        else -> remark
    }
}

/** 读到的会话或发送人。[saved] 是它在库里的一行，第一次写入来源时才有；[name]、[latest] 读的过程中一直更新 */
private class Facet(val kind: Int, val key: String, val chatType: Int) {
    var saved: QqSourceFacetEntity? = null
    val id: Long get() = saved!!.id
    @Volatile var name = ""
    /** [name] 取自什么时候的消息 */
    var namedAt = 0L
    var latest = 0L
    /** 会话里各发送人最近的群名片 */
    val members = HashMap<Facet, Member>()
}

private class Member(var card: String, var latest: Long)

/** 一条消息里的一张图：第一个 MD5 的家族记在来源上，[families] 是其余 MD5 的，[paths] 是推不出家族键的路径 */
private class PictureSource(
    val key: Long, val conversation: Facet, val sender: Facet, val time: Long, val picture: QqPictureElement,
    val family: Long?, val families: List<Long>, val paths: List<String>,
)

internal class QqSourceImporter(private val db: AppDatabase) {
    /**
     * 读取一个账号的聊天来源。读到的消息记下 [readStart]，完整读取后仍早于它的就是已在 QQ 里删除的。
     * [readMarks] 里的表增量读取；[reparse] 时也更新以前读过的消息的图片属性。
     * 读消息、算来源、写库同时进行；关联与统计由调用方在读完后补上
     */
    suspend fun import(
        snapshot: QqDatabaseSnapshot,
        account: QqAccount,
        accountNumber: Int,
        chatpicRoot: String,
        readStart: Long = System.currentTimeMillis(),
        readMarks: Map<String, QqReadMarkEntity> = emptyMap(),
        reparse: Boolean = false,
        onProgress: (Int, Int) -> Unit,
    ): QqImportResult = QqCopiedDatabaseReader(snapshot, account).use { reader ->
        val messages = reader.get("nt_msg.db") ?: error("QQ 消息数据库不存在")
        val names = QqNames(reader.get("group_info.db"), reader.get("profile_info.db"))
        val dao = db.qqSourceDao()
        val tables = listOf("group_msg_table" to 2, "c2c_msg_table" to 1).filter { (table, _) ->
            val columns = messages.columns(table)
            if (columns.isEmpty()) false else {
                require(columns.containsAll(listOf("40001", "40020", "40021", "40050", "40800"))) { "QQ 图片来源字段尚不兼容" }
                true
            }
        }
        check(tables.isNotEmpty()) { "QQ 消息表尚不兼容" }
        var processed = 0
        var skipped = 0
        var unreadable = 0
        var incompleteTables = 0
        val marks = mutableMapOf<String, QqReadMarkEntity>()
        val displayName = names.person(account.uid, "").displayName.ifBlank { "QQ 账号 $accountNumber" }
        dao.addAccount(QqSourceAccountEntity(account.key, displayName, System.currentTimeMillis()))
        val sources = QqSources(account, names, chatpicRoot)
        val records = flow {
            for ((table, chatType) in tables) {
                val started = System.currentTimeMillis()
                val previousProcessed = processed
                val mark = readMarks[table]
                val stats = QqMessageReader(messages).forEachBatch(table, messages.columns(table), mark) { records, batchStats ->
                    processed = previousProcessed + batchStats.inspected
                    onProgress(processed, 0)
                    emit(Triple(table, chatType, records))
                }
                skipped += stats.skipped
                unreadable += stats.unreadable
                if (stats.incompleteTable) incompleteTables++
                // 读不了的坏行每次都一样，不影响下次从这里继续
                if (!stats.incompleteTable) marks[table] = QqReadMarkEntity(
                    account.key, table, maxOf(stats.maxRowid, mark?.maxRowid ?: 0), mark?.fullReadAt ?: readStart,
                )
                Timber.i("QQ copied message scan: table=%s from=%s inspected=%d skipped=%d unreadable=%d incomplete=%s ms=%d",
                    table, if (mark == null) "start" else "mark", stats.inspected, stats.skipped, stats.unreadable,
                    stats.incompleteTable, System.currentTimeMillis() - started)
            }
        }
        var pictures = 0
        flow {
            var batch = ArrayList<PictureSource>(WRITE_BATCH)
            records.buffer(RECORD_BATCHES_AHEAD).collect { (table, chatType, records) ->
                records.forEach { sources.of(table, chatType, it, batch) }
                if (batch.size >= WRITE_BATCH) {
                    emit(batch)
                    batch = ArrayList(WRITE_BATCH)
                }
            }
            emit(batch)
        }.buffer(Channel.RENDEZVOUS).flowOn(Dispatchers.IO).collect { batch ->
            val known = write(batch, account.key, readStart, reparse)
            pictures += if (readMarks.isEmpty()) batch.size else batch.size - known
        }

        db.withTransaction {
            sources.facets.forEach { saveNames(it) }
            dao.putAccount(QqSourceAccountEntity(account.key, displayName, System.currentTimeMillis()))
        }
        onProgress(processed, 0)
        QqImportResult(pictures, skipped + sources.skipped, unreadable, incompleteTables, marks)
    }

    private suspend fun write(batch: List<PictureSource>, accountKey: String, readStart: Long, reparse: Boolean) = db.withTransaction {
        val dao = db.qqSourceDao()
        batch.forEach { source ->
            for (facet in arrayOf(source.conversation, source.sender)) if (facet.saved == null) facet.saved = dao.facet(facet.kind, facet.key)
                ?: QqSourceFacetEntity(kind = facet.kind, key = facet.key, name = facet.name, accountKey = accountKey, chatType = facet.chatType)
                    .let { it.copy(id = dao.addFacet(it)) }
        }
        // 按时间补查会再次读到已登记的来源，用标记读取时间时得到的行数去重
        batch.chunked(SQL_CHUNK).sumOf { chunk ->
            // 另记了家族或路径的，以前读过的不再登记
            val extra = chunk.filter { it.families.isNotEmpty() || it.paths.isNotEmpty() }
            val registered = if (reparse || extra.isEmpty()) emptySet() else dao.originIds(extra.map { it.key }).mapTo(HashSet()) { it.messageKey }
            // 整段都读过就不用再插入
            val known = dao.markSeen(chunk.map { it.key }, readStart)
            if (known < chunk.size) dao.insertOrigins(chunk.map { it.entity(readStart) })
            val register = extra.filter { it.key !in registered }
            if (register.isNotEmpty()) {
                val idOf = dao.originIds(register.map { it.key }).associate { it.messageKey to it.id }
                dao.insertFamilies(register.flatMap { source -> source.families.map { QqOriginFamilyEntity(it, idOf.getValue(source.key)) } })
                dao.insertPaths(register.flatMap { source -> source.paths.map { QqOriginPathEntity(it, idOf.getValue(source.key)) } })
            }
            // 按属性分组，只写有变化的
            if (reparse && known > 0) chunk.groupBy { it.picture.run { Triple(picType, picSubType, original) } }.forEach { (info, group) ->
                dao.updatePictureInfo(group.map { it.key }, info.first, info.second, info.third)
            }
            known
        }
    }

    /** 名称、最近时间与群名片，只写有变化的 */
    private suspend fun saveNames(facet: Facet) {
        val saved = facet.saved ?: return
        val dao = db.qqSourceDao()
        val updated = saved.copy(name = facet.name.ifEmpty { saved.name }, latestTime = maxOf(saved.latestTime, facet.latest))
        if (updated != saved) dao.updateFacet(updated.id, updated.name, updated.latestTime)
        if (facet.members.isEmpty()) return
        val known = dao.members(facet.id).associateBy { it.senderId }
        dao.putMembers(facet.members.mapNotNull { (sender, member) ->
            val old = known[sender.id]
            // 群名片取最近一条消息里的
            val card = if (member.card.isEmpty() || old != null && old.card.isNotEmpty() && old.latestTime > member.latest) old?.card.orEmpty() else member.card
            QqSourceMemberEntity(facet.id, sender.id, card, maxOf(member.latest, old?.latestTime ?: 0)).takeIf { it != old }
        })
    }

    private fun PictureSource.entity(readStart: Long) = QqOriginEntity(
        messageKey = key, conversationId = conversation.id, senderId = sender.id, chatType = conversation.chatType, messageTime = time,
        seenAt = readStart, picType = picture.picType, picSubType = picture.picSubType, sentOriginal = picture.original, family = family,
    )

    private companion object {
        /** 索引是随机写入，批太小会反复重写同一页，2,000 条一批要慢两倍 */
        const val WRITE_BATCH = 20_000

        /** 读消息最多提前这么多批 */
        const val RECORD_BATCHES_AHEAD = 4

        /** 旧版 SQLite 一条语句最多 999 个参数 */
        const val SQL_CHUNK = 400
    }
}

/** 由消息记录算出图片来源。每个发送人与会话只算一次键 */
private class QqSources(private val account: QqAccount, private val names: QqNames, private val chatpicRoot: String) {
    var skipped = 0
        private set
    private val senders = HashMap<String, Facet>()
    private val conversations = HashMap<Pair<Int, String>, Facet>()
    private val forwarded = Facet(0, QqForwardSource.KEY, QqForwardSource.CHAT_TYPE).apply { name = QqForwardSource.NAME }

    val facets: List<Facet> get() = conversations.values + senders.values + forwarded

    /** 把 [record] 里的图片来源加到 [out] */
    fun of(table: String, chatType: Int, record: QqMessageRecord, out: MutableList<PictureSource>) {
        val values = record.values
        val msgId = values[0]
        val senderUid = values[1]
        val peerUid = values[2]
        val peerUin = values[4].takeUnless { it == "0" || it.isEmpty() }
            ?: values[3].takeUnless { it == "0" || it.isEmpty() } ?: peerUid
        val senderUin = values[5].takeUnless { it == "0" }.orEmpty()
        val profile = names.person(senderUid, senderUin)
        val member = if (chatType == 2) names.member(peerUin, profile.uid.ifBlank { senderUid }, senderUin) else QqPerson("", "", "")
        val canonicalSender = profile.uid.ifBlank { member.uid.ifBlank { senderUid.ifBlank { "uin:$senderUin" } } }
        if (canonicalSender.isBlank() || canonicalSender == "uin:") {
            skipped++
            return
        }
        val sender = senders.getOrPut(canonicalSender) { Facet(1, opaqueKey(account.key, "sender", canonicalSender), 0) }
        val conversationId = if (chatType == 2) peerUin else names.person(peerUid, peerUin).uid.ifBlank { peerUid.ifBlank { "uin:$peerUin" } }
        val conversation = conversations.getOrPut(chatType to conversationId) {
            Facet(0, opaqueKey(account.key, "conversation", chatType.toString(), conversationId), chatType)
        }
        val conversationName = if (chatType == 2) names.group(peerUin) else names.person(peerUid, peerUin).displayName
        val historicalCard = cleanHistoricalName(values[7], senderUin)
        val historicalNickname = cleanHistoricalName(values[8], senderUin)
        val memberName = historicalCard.ifBlank { member.card }
        val senderName = profile.displayName.ifBlank { historicalNickname.ifBlank { member.nickname.ifBlank { memberName } } }
        // 没有缓存资料的，以最近一条消息里的昵称为准
        if (senderName.isNotBlank() && (profile.displayName.isNotBlank() || record.sentAt >= sender.namedAt)) {
            sender.name = senderName
            sender.namedAt = record.sentAt
        }
        if (conversationName.isNotBlank()) conversation.name = conversationName

        fun add(key: Long, picture: QqPictureElement, to: Facet, card: String) {
            val families = QqCachePaths.families(picture)
            val time = record.sentAt * 1000L
            out += PictureSource(key, to, sender, time, picture, families.firstOrNull(), families.drop(1),
                QqCachePaths.extraPaths(chatpicRoot, picture, families))
            to.latest = maxOf(to.latest, time)
            sender.latest = maxOf(sender.latest, time)
            val member = to.members.getOrPut(sender) { Member("", 0) }
            if (card.isNotEmpty() && time >= member.latest || member.card.isEmpty()) member.card = card
            member.latest = maxOf(member.latest, time)
        }
        record.pictures.forEachIndexed { index, picture ->
            add(messageKey(account.key, table, msgId, picture.elementId.ifBlank { index.toString() }, picture.md5s.joinToString(",")),
                picture, conversation, memberName)
        }
        // 合并转发统一归为一个会话，各层图片都算作转发者发送的
        record.forwardedPictures.forEach { item ->
            add(messageKey(account.key, table, msgId, "forwarded", item.identity, item.picture.md5s.joinToString(",")), item.picture, forwarded, "")
        }
    }
}

private fun cleanHistoricalName(name: String, uin: String): String {
    if (uin.isBlank()) return name
    if (name == uin) return ""
    // 旧版 QQ 迁移来的群名片可能带着 QQ 号
    return name.removeSuffix("($uin)").trim()
}

/** 只查询图片消息涉及的名称，不读取签名、手机号等资料 */
private class QqNames(private val groups: SQLiteDatabase?, private val profiles: SQLiteDatabase?) {
    private val groupColumns = groups?.let { mapOf("group_list" to it.columns("group_list"), "group_detail_info_ver1" to it.columns("group_detail_info_ver1"), "group_member3" to it.columns("group_member3")) }.orEmpty()
    private val profileColumns = profiles?.columns("profile_info_v6").orEmpty()
    private val people = mutableMapOf<Pair<String, String>, QqPerson>()
    private val members = mutableMapOf<Triple<String, String, String>, QqPerson>()
    private val groupNames = mutableMapOf<String, String>()

    fun person(uid: String, uin: String): QqPerson = people.getOrPut(uid to uin) {
        if (profiles == null || !profileColumns.containsAll(listOf("1000", "20002"))) return@getOrPut QqPerson(uid.takeIf { it.startsWith("u_") }.orEmpty(), "", "")
        val fields = "[1000],[20002]," + if ("20009" in profileColumns) "[20009]" else "NULL"
        fun query(condition: String, value: String): QqPerson? = profiles.rawQuery("SELECT $fields FROM profile_info_v6 WHERE $condition = ? LIMIT 1", arrayOf(value)).use { c ->
            if (c.moveToFirst()) QqPerson(c.text(0), c.text(1), c.text(2)) else null
        }
        if (uid.startsWith("u_")) query("[1000]", uid)?.let { return@getOrPut it }
        if (uin.matches(Regex("[1-9][0-9]*")) && "1002" in profileColumns) query("[1002]", uin)?.let { return@getOrPut it }
        QqPerson(uid.takeIf { it.startsWith("u_") }.orEmpty(), "", "")
    }

    fun member(group: String, uid: String, uin: String): QqPerson = members.getOrPut(Triple(group, uid, uin)) {
        val columns = groupColumns["group_member3"].orEmpty()
        if (groups == null || !columns.containsAll(listOf("60001", "1000", "20002", "64003"))) return@getOrPut QqPerson("", "", "")
        val byUid = uid.startsWith("u_")
        if (!byUid && (uin.isBlank() || "1002" !in columns)) return@getOrPut QqPerson("", "", "")
        val field = if (byUid) "1000" else "1002"
        groups.rawQuery("SELECT [1000],[20002],[64003] FROM group_member3 WHERE [60001]=? AND [$field]=? LIMIT 1", arrayOf(group, if (byUid) uid else uin)).use { c ->
            if (c.moveToFirst()) QqPerson(c.text(0), c.text(1), "", c.text(2)) else QqPerson("", "", "")
        }
    }

    fun group(uin: String): String = groupNames.getOrPut(uin) {
        if (groups == null) return@getOrPut ""
        for (table in listOf("group_list", "group_detail_info_ver1")) {
            if (!groupColumns[table].orEmpty().containsAll(listOf("60001", "60007"))) continue
            groups.rawQuery("SELECT [60007] FROM $table WHERE [60001] = ? LIMIT 1", arrayOf(uin)).use { c ->
                if (c.moveToFirst() && c.text(0).isNotBlank()) return@getOrPut c.text(0)
            }
        }
        ""
    }
}
