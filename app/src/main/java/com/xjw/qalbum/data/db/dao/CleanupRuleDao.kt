package com.xjw.qalbum.data.db.dao

import androidx.room.Dao
import androidx.room.RawQuery
import androidx.sqlite.db.SupportSQLiteQuery

/** 清理规则的统计，SQL 由 RuleSql 拼出，结果经 StatsCache 缓存 */
@Dao
interface CleanupRuleDao {

    @RawQuery
    suspend fun stats(query: SupportSQLiteQuery): RuleStats

    @RawQuery
    suspend fun days(query: SupportSQLiteQuery): List<RuleDayRow>

    @RawQuery
    suspend fun ids(query: SupportSQLiteQuery): List<Long>
}

/** 规则命中的张数与大小 */
data class RuleStats(val count: Int, val bytes: Long)

/** 按天汇总，按时间清理页再合成月份 */
data class RuleDayRow(val bucketKey: Long, val count: Int, val bytes: Long)
