package com.xjw.qalbum.qq

import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.QqSourceStatsSql
import com.xjw.qalbum.data.db.QqSourceStatsSql.FacetKind
import com.xjw.qalbum.data.db.dao.QqReadBaseline
import com.xjw.qalbum.data.db.long
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 来源统计的整体重建，第一次读取、升级与清除索引后执行。
 *
 * 按行数分段提交，期间其他写入可以插队，内存里也只放一小段；大群与热门表情占了大部分行，不能按分类或图片 id 分段。
 * 步骤见 QqSourceStatsSql。
 */
internal class QqSourceStatsBuilder(
    private val db: AppDatabase,
    private val facetRows: Int = FACET_ROWS,
    private val linkRows: Int = LINK_ROWS,
    private val maxNewOrigins: Long = MAX_NEW_ORIGINS,
    private val maxNewLinks: Long = MAX_NEW_LINKS,
) {

    suspend fun rebuild(onProgress: (Float?) -> Unit) {
        val sql = db.openHelper.writableDatabase
        onProgress(null)
        val (existing, origins) = db.withTransaction {
            sql.execSQL(QqSourceStatsSql.ENSURE_CACHE_ROW)
            sql.long("SELECT COALESCE(MAX(id), 0) FROM qq_source_facets") to sql.long("SELECT COALESCE(MAX(rowid), 0) FROM qq_origins")
        }
        FacetKind.entries.forEachIndexed { index, kind ->
            var after = ""
            var rows = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val upTo = db.withTransaction {
                    QqSourceStatsSql.facetKeyBoundary(sql, kind, after, facetRows).also { QqSourceStatsSql.insertFacets(sql, kind, after, it) }
                }
                rows += facetRows
                onProgress(FACETS_END * (index + fraction(rows, origins)) / FacetKind.entries.size)
                after = upTo ?: break
            }
            var id = 0L
            while (id < existing) {
                currentCoroutineContext().ensureActive()
                val from = id
                id = minOf(id + FACET_IDS, existing)
                db.withTransaction { QqSourceStatsSql.refreshFacets(sql, kind, from, id) }
            }
        }

        val lastOrigin = db.withTransaction {
            sql.execSQL("DELETE FROM qq_source_members")
            sql.long("SELECT COALESCE(MAX(rowid), 0) FROM qq_origins")
        }
        var origin = 0L
        while (origin < lastOrigin) {
            currentCoroutineContext().ensureActive()
            val from = origin
            origin = minOf(origin + QqSourceStatsSql.MEMBER_ROWS, lastOrigin)
            db.withTransaction { QqSourceStatsSql.mergeMembers(sql, from, origin) }
            onProgress(FACETS_END + (MEMBERS_END - FACETS_END) * fraction(origin, lastOrigin))
        }
        db.withTransaction { QqSourceStatsSql.updateSenderSearchText(sql, touchedOnly = false) }

        val (minId, maxId) = db.query(SimpleSQLiteQuery(QqSourceStatsSql.LINKED_IMAGE_RANGE)).use { cursor ->
            cursor.moveToFirst()
            cursor.getLong(0) to cursor.getLong(1)
        }
        var done = minId - 1
        while (done < maxId) {
            currentCoroutineContext().ensureActive()
            val from = done
            done = db.withTransaction {
                (QqSourceStatsSql.linkedImageBoundary(sql, from, linkRows) ?: maxId).also { QqSourceStatsSql.contextsInRange(sql, from, it) }
            }
            onProgress(MEMBERS_END + (1 - MEMBERS_END) * fraction(done - minId + 1, maxId - minId + 1))
        }

        db.withTransaction {
            QqSourceStatsSql.contextsInRange(sql, maxId, Long.MAX_VALUE)
            QqSourceStatsSql.recount.forEach(sql::execSQL)
        }
    }

    /**
     * 读取来源后的增量更新，[baseline] 之后新增的计入统计。返回 false 时要整体重建：统计已标脏，或新增太多、
     * 一个事务放不进内存
     */
    suspend fun applyNew(baseline: QqReadBaseline, renamed: Set<Pair<Int, String>>): Boolean = db.withTransaction {
        val dao = db.qqSourceDao()
        if (dao.cacheDirty()) return@withTransaction false
        val last = dao.readBaseline()
        if (last.origins - baseline.origins > maxNewOrigins || last.links - baseline.links > maxNewLinks) {
            dao.markDirty()
            return@withTransaction false
        }
        QqSourceStatsSql.applyNew(db.openHelper.writableDatabase, baseline.origins, baseline.links, renamed)
        true
    }

    private fun fraction(done: Long, total: Long): Float = if (total <= 0) 1f else (done.toFloat() / total).coerceIn(0f, 1f)

    private companion object {
        /** 补分类时每段的来源数 */
        const val FACET_ROWS = 20_000

        /** 重算名称时每段的分类数 */
        const val FACET_IDS = 500L

        /** 投影时每段的关联数：太小会反复重写同一批索引页，太大长时间占住写锁 */
        const val LINK_ROWS = 100_000

        /** 分类与群名片在进度里的结束位置，其余是投影 */
        const val FACETS_END = 0.1f
        const val MEMBERS_END = 0.2f

        /** 增量更新一次最多处理的新来源与新关联 */
        const val MAX_NEW_ORIGINS = 200_000L
        const val MAX_NEW_LINKS = 500_000L
    }
}
