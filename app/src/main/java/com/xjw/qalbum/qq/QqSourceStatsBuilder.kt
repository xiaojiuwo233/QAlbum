package com.xjw.qalbum.qq

import androidx.room.withTransaction
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.QqSourceStatsSql
import com.xjw.qalbum.data.db.dao.QqReadBaseline
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 读到新消息后，给已入库的图片补上会话与发送人，并计入统计 */
internal class QqSourceStatsBuilder(
    private val db: AppDatabase,
    private val imageRows: Long = IMAGE_ROWS,
    private val originRows: Long = ORIGIN_ROWS,
    private val maxIncrement: Long = MAX_INCREMENT,
) {
    private class Step(val sql: String, val from: Long, val to: Long, val rows: Long)

    /**
     * 处理 [baseline] 之后读到的消息。新增不多时由触发器随写随算；第一次读取、新增很多或已经标脏时先停下触发器，写完再一次算好。
     * 分段提交，期间其他写入可以插队；中途停下后从同一位置再来，已有的跳过
     */
    suspend fun update(baseline: QqReadBaseline, onProgress: (Float) -> Unit = {}) {
        val sql = db.openHelper.writableDatabase
        val dao = db.qqSourceDao()
        val last = dao.readBaseline()
        val recount = dao.cacheDirty() || last.origins - baseline.origins > maxIncrement
        if (recount) dao.markDirty()
        val steps = listOf(
            // 从头来时图片比消息少，按图片找更快
            if (baseline.origins == 0L) Step(QqSourceStatsSql.PROJECT_IMAGES, 0, dao.maxImageId(), imageRows)
            else Step(QqSourceStatsSql.PROJECT_ORIGINS, baseline.origins, last.origins, originRows),
            Step(QqSourceStatsSql.PROJECT_FAMILIES, baseline.families, last.families, originRows),
            Step(QqSourceStatsSql.PROJECT_PATHS, baseline.paths, last.paths, originRows),
        )
        val total = steps.sumOf { it.to - it.from }
        var done = 0L
        for (step in steps) {
            var from = step.from
            while (from < step.to) {
                currentCoroutineContext().ensureActive()
                val upTo = minOf(from + step.rows, step.to)
                db.withTransaction { sql.execSQL(step.sql, arrayOf<Any>(from, upTo)) }
                done += upTo - from
                from = upTo
                onProgress(done.toFloat() / total)
            }
        }
        if (recount) db.withTransaction { QqSourceStatsSql.recount.forEach(sql::execSQL) }
    }

    private companion object {
        /** 每段的图片数与消息数：太小会反复重写同一批索引页，太大长时间占住写锁 */
        const val IMAGE_ROWS = 5_000L
        const val ORIGIN_ROWS = 20_000L

        /** 新增超过这么多时，一次算完比逐条增减快 */
        const val MAX_INCREMENT = 100_000L
    }
}
