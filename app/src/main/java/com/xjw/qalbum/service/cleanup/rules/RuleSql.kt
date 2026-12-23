package com.xjw.qalbum.service.cleanup.rules

import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import com.xjw.qalbum.data.paging.gridQuery
import com.xjw.qalbum.domain.model.SourceSort

/** 把规则条件拼成具体查询；[part] 来自 [CleanupRule.where] */
object RuleSql {

    private fun query(sql: String, args: List<Any>): SupportSQLiteQuery = SimpleSQLiteQuery(sql, args.toTypedArray())

    /** 大小口径：整张图用家族合计，只处理单个文件的用文件自身大小 */
    private fun bytes(scope: RuleScope) = if (scope == RuleScope.PICTURE) "i.variant_bytes" else "i.size"

    /** 预览网格的有序清单 */
    fun index(part: SqlPart, scope: RuleScope, sort: SourceSort): SupportSQLiteQuery =
        gridQuery("images i WHERE ${part.sql}", part.args, sort, id = "i.id", time = "i.mtime", bytes = bytes(scope))

    fun stats(part: SqlPart, scope: RuleScope): SupportSQLiteQuery =
        query("SELECT COUNT(*) AS count, COALESCE(SUM(${bytes(scope)}), 0) AS bytes FROM images i WHERE ${part.sql}", part.args)

    /** 按天汇总张数与大小（按时间清理页） */
    fun days(part: SqlPart, scope: RuleScope): SupportSQLiteQuery =
        query(
            "SELECT i.date_bucket AS bucketKey, COUNT(*) AS count, COALESCE(SUM(${bytes(scope)}), 0) AS bytes " +
                "FROM images i WHERE ${part.sql} GROUP BY i.date_bucket",
            part.args,
        )

    /** 全部命中项（定时清理用） */
    fun ids(part: SqlPart): SupportSQLiteQuery =
        query("SELECT i.id FROM images i WHERE ${part.sql} ORDER BY i.mtime DESC, i.id DESC", part.args)
}
