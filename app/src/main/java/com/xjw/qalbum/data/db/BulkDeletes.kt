package com.xjw.qalbum.data.db

import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * 大批量删除时的数据库设置。Android 的 SQLite 默认把删掉的页写零、每次提交都回收空页，删除几百 MB 时要多写上 GB。
 * 所以期间关掉安全删除、改为增量回收，删完由 [reclaim] 一次收完
 */
internal object BulkDeletes {

    /** 按上面的设置执行 [block]。没走到 [reclaim] 且空页多时留在增量回收，否则下一次提交就要把空页一次收完 */
    suspend fun <T> run(db: AppDatabase, block: suspend (SupportSQLiteDatabase) -> T): T {
        val sql = db.openHelper.writableDatabase
        val secure = db.withTransaction { sql.long("PRAGMA secure_delete") }
        db.withTransaction { sql.long("PRAGMA secure_delete = 0") }
        db.withTransaction { sql.long("PRAGMA auto_vacuum = $INCREMENTAL") }
        try {
            return block(sql)
        } finally {
            withContext(NonCancellable) {
                if (sql.long("PRAGMA freelist_count") <= STEP_PAGES) db.withTransaction { sql.long("PRAGMA auto_vacuum = $FULL") }
                db.withTransaction { sql.long("PRAGMA secure_delete = $secure") }
            }
        }
    }

    /** 切回自动回收，在这次提交里把空页还给系统。分步回收每页都要查空页表，空页上百万时要几个小时 */
    suspend fun reclaim(db: AppDatabase, sql: SupportSQLiteDatabase, progress: (String, Long, Long) -> Unit) {
        currentCoroutineContext().ensureActive()
        progress("释放空间", 0, 0)
        db.withTransaction { sql.long("PRAGMA auto_vacuum = $FULL") }
    }

    private const val FULL = 1L
    private const val INCREMENTAL = 2L

    /** 空页少于这么多（16 MB）时可以直接切回自动回收 */
    private const val STEP_PAGES = 4_096
}

/** 查一个数，也用来设置 PRAGMA；没有结果时为 0 */
internal fun SupportSQLiteDatabase.long(sql: String): Long = query(sql).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L }
