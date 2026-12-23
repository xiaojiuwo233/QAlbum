package com.xjw.qalbum.qq

import androidx.room.withTransaction
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.BulkDeletes
import com.xjw.qalbum.data.db.QqSourceStatsSql
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 清除来源索引，分批提交，否则会长时间占住写锁。中途停下后可以再清一次接着删 */
internal class QqSourceIndexClearer(private val db: AppDatabase) {
    suspend fun clear(onProgress: (String, Long, Long) -> Unit) = BulkDeletes.run(db) { sql ->
        db.withTransaction { QqSourceStatsSql.zero.forEach(sql::execSQL) }
        var total = TABLES.sumOf { (table, _) ->
            sql.query("SELECT COUNT(*) FROM $table").use { it.moveToFirst(); it.getLong(0) }
        }
        var done = 0L
        for ((table, label) in TABLES) {
            onProgress(label, done, total)
            while (true) {
                currentCoroutineContext().ensureActive()
                val removed = db.withTransaction {
                    sql.delete(table, "rowid IN (SELECT rowid FROM $table ORDER BY rowid LIMIT $BATCH_SIZE)", null)
                }
                if (removed == 0) break
                done += removed
                // 期间扫描入库可能补上少量关联
                total = maxOf(total, done)
                onProgress(label, done, total)
            }
        }
        // 期间扫描入库的图可能又补上几条
        db.withTransaction {
            sql.execSQL("DELETE FROM qq_image_contexts")
            sql.execSQL("UPDATE qq_source_cache SET dirty = 0 WHERE id = 1")
        }
        BulkDeletes.reclaim(db, sql, onProgress)
    }

    private companion object {
        // 批太大占内存，太小又慢
        const val BATCH_SIZE = 10_000

        val TABLES = listOf(
            // 中途退出后要从头读取
            "qq_read_marks" to "清除读取进度",
            "qq_image_contexts" to "清除来源统计",
            "qq_source_members" to "清除来源统计",
            "qq_origin_paths" to "清除消息来源",
            "qq_origin_families" to "清除消息来源",
            "qq_origins" to "清除消息来源",
            "qq_source_facets" to "清除来源分类",
            "qq_source_accounts" to "清除账号索引",
        )
    }
}
