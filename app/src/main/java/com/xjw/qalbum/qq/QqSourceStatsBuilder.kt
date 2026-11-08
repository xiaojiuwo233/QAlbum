package com.xjw.qalbum.qq

import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.QqSourceStatsSql
import com.xjw.qalbum.data.db.QqSourceStatsSql.FacetKind
import com.xjw.qalbum.data.db.dao.QqReadBaseline
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 来源统计的整体重建（第一次读取、升级、清除索引后执行；日常删图由触发器、读取来源由 [applyNew] 增量维护）。
 *
 * 分四步、每段一个短事务，期间其他写入（删图、扫描）可以插队；每段只在内存里放一小段（见 QqSourceStatsSql 开头），
 * 几百万条来源也不会把内存用光。分段都按行数（[facetRows] 条来源、[linkRows] 条关联），不按键数或 id 跨度：
 * 大群、热门表情集中了大部分行，按键数或 id 跨度分的一段在手机上要占住写锁几分钟，进度也一动不动。
 * 1. 补齐分类（沿索引按键分组），已有的分类按全部来源重算名称；
 * 2. 群名片与最近时间：按来源行号分段汇总并入，再由群名片算发送人的搜索文本；
 * 3. 把消息关联投影进 qq_image_contexts（已有行跳过，浏览不受影响）；
 * 4. 补上重建期间新入库的图片，按当前状态重算计数并清除脏标记。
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
     * 读取来源后的增量更新（见 QqSourceStatsSql.applyNew）：[baseline] 之后新增的来源与关联计入统计，
     * [renamed] 里改了名的会话（0）/ 发送人（1）重算名称。缓存已标脏（等整体重建）时什么也不做，返回 false。
     * 新增的太多（第一次读一个大账号、解析规则更新后补上的关联）时也返回 false，并标脏交给分段的整体重建：
     * 增量更新在一个事务里汇总全部新增，几百万条时内存不够。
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

    private fun androidx.sqlite.db.SupportSQLiteDatabase.long(sql: String): Long = query(sql).use { c -> c.moveToFirst(); c.getLong(0) }

    private fun fraction(done: Long, total: Long): Float = if (total <= 0) 1f else (done.toFloat() / total).coerceIn(0f, 1f)

    private companion object {
        /** 补齐分类时每段的来源条数 */
        const val FACET_ROWS = 20_000

        /** 已有分类重算名称时每段的分类数 */
        const val FACET_IDS = 500L

        /**
         * 投影关联时每段的关联条数。按分类排的两个索引是随机插入，段越小同一批索引页重写得越多（2 万条一段总时间翻倍），
         * 段越大占住写锁越久
         */
        const val LINK_ROWS = 100_000

        /** 进度：分类做到这里，群名片做到这里，其余是投影关联 */
        const val FACETS_END = 0.1f
        const val MEMBERS_END = 0.2f

        /** 增量更新一次最多汇总的新来源 / 新关联（内存几十 MB）；更多时整体重建 */
        const val MAX_NEW_ORIGINS = 200_000L
        const val MAX_NEW_LINKS = 500_000L
    }
}
