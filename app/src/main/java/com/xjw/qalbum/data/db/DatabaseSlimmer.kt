package com.xjw.qalbum.data.db

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * 数据库的占用与精简（设置 → 存储空间）。空出来的页平时每次提交都自动还给系统；清除来源索引中途停下会留下一批
 * （见 [BulkDeletes]），精简就是把它们还回去。
 */
class DatabaseSlimmer(private val context: Context, private val db: AppDatabase, private val name: String = AppDatabase.DB_NAME) {

    /** [freeBytes] 是精简后大约能省下的 */
    data class Usage(
        val fileBytes: Long,
        val walBytes: Long,
        val freeBytes: Long,
        val images: Int,
        val sources: Int,
        val videos: Int,
    ) {
        val totalBytes: Long get() = fileBytes + walBytes
    }

    suspend fun usage(): Usage = withContext(Dispatchers.IO) {
        val file = context.getDatabasePath(name)
        val sql = db.openHelper.readableDatabase
        Usage(
            fileBytes = file.length(),
            walBytes = File(file.path + "-wal").length(),
            freeBytes = sql.long("PRAGMA freelist_count") * sql.long("PRAGMA page_size"),
            images = sql.long("SELECT COUNT(*) FROM images").toInt(),
            sources = sql.long("SELECT COUNT(*) FROM qq_origins").toInt(),
            videos = sql.long("SELECT COUNT(*) FROM videos").toInt(),
        )
    }

    /**
     * 精简；[progress]（说明, 已完成, 总数）。返回数据库文件省下的字节数。
     * 调用方保证期间不读取聊天来源（见 QqSourceRepository.exclusive）。
     */
    suspend fun slim(progress: (String, Long, Long) -> Unit): Long = withContext(Dispatchers.IO) {
        val file = context.getDatabasePath(name)
        fun size() = file.length() + File(file.path + "-wal").length()
        val before = size()
        BulkDeletes.run(db) { BulkDeletes.reclaim(db, it, progress) }
        val after = size()
        Timber.i("Database slimmed: %d -> %d bytes", before, after)
        (before - after).coerceAtLeast(0)
    }

    private fun SupportSQLiteDatabase.long(statement: String): Long =
        query(statement).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L }
}
