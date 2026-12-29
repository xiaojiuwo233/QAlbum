package com.xjw.qalbum.qq

import android.database.sqlite.SQLiteDatabaseCorruptException
import com.google.protobuf.InvalidProtocolBufferException
import com.xjw.qalbum.data.db.entity.QqReadMarkEntity
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import net.zetetic.database.sqlcipher.SQLiteDatabase
import timber.log.Timber

internal data class QqMessageRecord(
    val values: List<String>,
    val sentAt: Long,
    val pictures: List<QqPictureElement>,
    val forwardedPictures: List<QqForwardPicture> = emptyList(),
)

/** [maxRowid] 是检查过的最大行号，没读到为 0 */
internal data class QqMessageReadStats(
    val inspected: Int = 0,
    val skipped: Int = 0,
    val unreadable: Int = 0,
    val incompleteTable: Boolean = false,
    val maxRowid: Long = 0,
)

/** 分批读取消息表的副本，始终按行号顺序。遇到坏页时从索引取行号绕过去，之后再回到按表读取 */
internal class QqMessageReader(private val database: SQLiteDatabase) {
    /** 增量读取时，除了 [mark] 之后的行，还要补查行号较小的新消息 */
    suspend fun forEachBatch(
        table: String,
        columns: Set<String>,
        mark: QqReadMarkEntity? = null,
        consume: suspend (List<QqMessageRecord>, QqMessageReadStats) -> Unit,
    ): QqMessageReadStats {
        require(table in setOf("group_msg_table", "c2c_msg_table"))
        val fields = listOf("40001", "40020", "40021", "40027", "40030", "40033", "40050", "40090", "40093", "40011")
        val select = fields.joinToString(",") { if (it in columns) "[$it]" else "NULL" }
        val cache = if ("40900" in columns) "[40900]" else "NULL"
        val forwardCandidate = if ("40011" in columns) "[40011] IN (8,11)" else "1"
        // 只取可能有图片的消息：按字节特征筛选图片段（45002 = 2）、转发段（16）与卡片段（10），纯文字消息不必取出解析
        val content = "CAST([40800] AS BLOB)"
        val candidates = "(instr($content, X'D0FC1502') > 0 OR instr($content, X'D0FC1510') > 0 OR " +
            "instr($content, X'D0FC150A') > 0 OR ($forwardCandidate AND $cache IS NOT NULL))"
        var stats = QqMessageReadStats()

        suspend fun readRows(ids: List<Long>, sparse: Boolean): Batch {
            currentCoroutineContext().ensureActive()
            return try {
                // 按时间补查的行号不连续，不能把首尾之间的旧消息一起读进来
                val range = when {
                    ids.size == 1 -> "rowid = ?"
                    sparse -> "rowid IN (${ids.joinToString(",") { "?" }})"
                    else -> "rowid BETWEEN ? AND ?"
                }
                val args = if (sparse || ids.size == 1) ids else listOf(ids.first(), ids.last())
                val sql = "SELECT $select, CASE WHEN length([40800]) <= ${QqPictureCodec.MAX_MESSAGE_BYTES} THEN [40800] ELSE NULL END, " +
                    "CASE WHEN $forwardCandidate AND length($cache) <= $INLINE_CACHE_BYTES THEN $cache ELSE NULL END, length($cache), length([40800]), rowid " +
                    "FROM $table NOT INDEXED WHERE $range AND $candidates ORDER BY rowid"
                val rows = mutableListOf<QqMessageRecord>()
                var skipped = 0
                database.rawQuery(sql, args.map { it.toString() }.toTypedArray()).use { cursor ->
                    while (cursor.moveToNext()) {
                        currentCoroutineContext().ensureActive()
                        val decoded = if (cursor.isNull(10)) {
                            if (cursor.getLong(13) > QqPictureCodec.MAX_MESSAGE_BYTES) skipped++
                            QqDecodedElements(emptyList(), false)
                        } else try { QqPictureCodec.decodeElements(cursor.getBlob(10)) }
                        catch (_: InvalidProtocolBufferException) { skipped++; QqDecodedElements(emptyList(), false) }
                        // 11 是合并转发，旧版为元素类型 16；回复（9）里的缓存不属于回复者
                        val forwarded = if (cursor.getInt(9) == 11 || (cursor.getInt(9) != 9 && decoded.hasForward)) {
                            val size = cursor.getLong(12)
                            when {
                                size <= 0 -> { skipped++; emptyList() }
                                size > QqForwardPictureCodec.MAX_CACHE_BYTES -> { skipped++; emptyList() }
                                else -> {
                                    val bytes = if (!cursor.isNull(11)) cursor.getBlob(11)
                                        else readCache(table, cursor.getLong(14), size.toInt())
                                    val cached = QqForwardPictureCodec.decode(bytes)
                                    if (cached.incomplete) skipped++
                                    cached.pictures
                                }
                            }
                        } else emptyList()
                        if (decoded.pictures.isNotEmpty() || forwarded.isNotEmpty()) {
                            rows += QqMessageRecord(fields.indices.map { cursor.text(it) }, cursor.getLong(6), decoded.pictures, forwarded)
                        }
                    }
                }
                // 整批读完才交出去，失败后重读不会重复
                Batch(rows, skipped)
            } catch (_: SQLiteDatabaseCorruptException) {
                if (ids.size == 1) Batch(unreadable = 1)
                else {
                    val middle = ids.size / 2
                    val left = readRows(ids.subList(0, middle), sparse)
                    val right = readRows(ids.subList(middle, ids.size), sparse)
                    Batch(left.rows + right.rows, left.skipped + right.skipped, left.unreadable + right.unreadable)
                }
            }
        }

        // [ids] 从小到大
        suspend fun consumeIds(ids: List<Long>, sparse: Boolean = false) {
            val batch = readRows(ids, sparse)
            stats = QqMessageReadStats(stats.inspected + ids.size, stats.skipped + batch.skipped,
                stats.unreadable + batch.unreadable, stats.incompleteTable, maxOf(stats.maxRowid, ids.last()))
            consume(batch.rows, stats)
        }

        // 从覆盖索引取 [afterId] 之后的 [limit] 个行号，没有可用的索引时为 null
        suspend fun indexedAfter(afterId: Long?, limit: Int): List<Long>? {
            for (index in coveringIndexes(table)) {
                currentCoroutineContext().ensureActive()
                try {
                    val where = if (afterId == null) "" else " WHERE rowid > ?"
                    val args = afterId?.let { arrayOf(it.toString()) } ?: emptyArray<String>()
                    val sql = "SELECT rowid FROM $table INDEXED BY ${quote(index)}$where ORDER BY rowid LIMIT $limit"
                    val covering = database.rawQuery("EXPLAIN QUERY PLAN $sql", args).use { plan ->
                        var found = false
                        while (plan.moveToNext()) if (plan.getString(3).contains("COVERING INDEX", true)) found = true
                        found
                    }
                    if (!covering) continue
                    return database.rawQuery(sql, args).use { cursor ->
                        buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) }
                    }
                } catch (_: SQLiteDatabaseCorruptException) {
                    // 这个索引也有坏页，换下一个
                }
            }
            return null
        }

        // 索引也读不了时，从末尾往前读坏页另一侧，表记为没读完整
        suspend fun readTailAfter(afterId: Long?): QqMessageReadStats {
            var before: Long? = null
            while (true) {
                currentCoroutineContext().ensureActive()
                val conditions = mutableListOf<String>()
                val args = mutableListOf<String>()
                afterId?.let { conditions += "rowid > ?"; args += it.toString() }
                before?.let { conditions += "rowid < ?"; args += it.toString() }
                val where = if (conditions.isEmpty()) "" else " WHERE " + conditions.joinToString(" AND ")
                val ids: List<Long> = try {
                    database.rawQuery("SELECT rowid FROM $table NOT INDEXED$where ORDER BY rowid DESC LIMIT $TAIL_BATCH", args.toTypedArray()).use { cursor ->
                        buildList<Long> { while (cursor.moveToNext()) add(cursor.getLong(0)) }
                    }
                } catch (_: SQLiteDatabaseCorruptException) { return stats.copy(incompleteTable = true) }
                if (ids.isEmpty()) return stats.copy(incompleteTable = true)
                consumeIds(ids.asReversed())
                before = ids.last()
            }
        }

        // QQ 群聊里自己发的消息行号可能比后来收到的消息大，所以旧行号以内的按发送时间补查。
        // 从上次完整读取的前一天开始，读取之前发出、之后才同步到手机的也能补上；旧行号之后的不论时间，仍按行号读。
        var after: Long? = null
        if (mark != null) {
            // +rowid 让 SQLite 优先用含发送时间的覆盖索引，而不是按主键遍历整个消息表。
            val sql = "SELECT rowid FROM $table WHERE [40050] >= ? AND +rowid <= CAST(? AS INTEGER) ORDER BY +rowid"
            val args = arrayOf(((mark.fullReadAt - LATE_SYNC_MS) / 1000).toString(), mark.maxRowid.toString())
            database.rawQuery(sql, args).use { cursor ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val ids = try {
                        buildList<Long> { while (size < BATCH_SIZE && cursor.moveToNext()) add(cursor.getLong(0)) }
                    } catch (_: SQLiteDatabaseCorruptException) {
                        // 时间索引或表有坏页，改从已交付的位置顺序读，沿用下面的坏页恢复
                        Timber.w("QQ copied messages unreadable: table=%s operation=recent_rowids", table)
                        break
                    }
                    if (ids.isEmpty()) {
                        after = mark.maxRowid
                        break
                    }
                    consumeIds(ids, sparse = true)
                    after = ids.last()
                }
            }
        }

        // 连续读不了时每次取的数量翻倍，更快绕过坏页
        var detour = BATCH_SIZE
        var detours = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val ids: List<Long>? = try {
                val where = if (after == null) "" else " WHERE rowid > ?"
                val args = after?.let { arrayOf(it.toString()) } ?: emptyArray<String>()
                database.rawQuery("SELECT rowid FROM $table NOT INDEXED$where ORDER BY rowid LIMIT $BATCH_SIZE", args).use { cursor ->
                    buildList<Long> { while (cursor.moveToNext()) add(cursor.getLong(0)) }
                }
            } catch (_: SQLiteDatabaseCorruptException) {
                null
            }
            if (ids == null) {
                if (detours == 0) Timber.w("QQ copied messages unreadable: table=%s operation=rowids", table)
                detours++
                val next = indexedAfter(after, detour) ?: return readTailAfter(after)
                if (next.isEmpty()) break
                next.chunked(BATCH_SIZE).forEach { consumeIds(it) }
                after = next.last()
                detour = minOf(detour * 2, MAX_DETOUR)
                continue
            }
            if (ids.isEmpty()) break
            consumeIds(ids)
            after = ids.last()
            detour = BATCH_SIZE
        }
        if (detours > 0) Timber.i("QQ copied rowid recovery: table=%s method=covering_index detours=%d", table, detours)
        return stats
    }

    /** 很大的转发内容分块读取，单行不能超过 CursorWindow */
    private suspend fun readCache(table: String, rowid: Long, size: Int): ByteArray {
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            currentCoroutineContext().ensureActive()
            val count = minOf(CACHE_CHUNK_BYTES, size - offset)
            database.rawQuery("SELECT substr([40900],?,?) FROM $table NOT INDEXED WHERE rowid=?",
                arrayOf((offset + 1).toString(), count.toString(), rowid.toString())).use { cursor ->
                if (!cursor.moveToFirst()) throw SQLiteDatabaseCorruptException("Copied message record missing")
                val chunk = cursor.getBlob(0)
                if (chunk.size != count) throw SQLiteDatabaseCorruptException("Copied message cache incomplete")
                chunk.copyInto(bytes, offset)
            }
            offset += count
        }
        return bytes
    }

    private fun coveringIndexes(table: String): List<String> = database.rawQuery("PRAGMA index_list($table)", emptyArray<String>()).use { cursor ->
        buildList {
            val partial = cursor.getColumnIndex("partial")
            while (cursor.moveToNext()) if (partial < 0 || cursor.getInt(partial) == 0) add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
        }
    }

    private fun quote(identifier: String) = "\"${identifier.replace("\"", "\"\"")}\""

    private data class Batch(
        val rows: List<QqMessageRecord> = emptyList(),
        val skipped: Int = 0,
        val unreadable: Int = 0,
    )

    private companion object {
        const val BATCH_SIZE = 512
        const val LATE_SYNC_MS = 24L * 60 * 60 * 1000

        /** 坏页所在的一批读不到，所以每批小一些 */
        const val TAIL_BATCH = 128

        /** 一次最多从索引取这么多行号，一个 CursorWindow 装得下 */
        const val MAX_DETOUR = 16_384
        const val INLINE_CACHE_BYTES = 256 * 1024
        const val CACHE_CHUNK_BYTES = 128 * 1024
    }
}
