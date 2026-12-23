package com.xjw.qalbum.data.db.dao

import androidx.room.Dao
import androidx.room.RawQuery
import androidx.sqlite.db.SupportSQLiteQuery

/** 清理规则的统计（SQL 由 RuleSql 按规则拼出，作用在别名为 i 的 images 上），结果经 StatsCache 缓存 */
@Dao
interface CleanupRuleDao {

    @RawQuery
    suspend fun stats(query: SupportSQLiteQuery): RuleStats

    @RawQuery
    suspend fun days(query: SupportSQLiteQuery): List<RuleDayRow>

    @RawQuery
    suspend fun ids(query: SupportSQLiteQuery): List<Long>
}

/** 规则命中的张数与大小（整张图按全部版本合计，只处理单个文件的按文件自身大小） */
data class RuleStats(val count: Int, val bytes: Long)

/** 按天汇总（按时间清理页用，Kotlin 侧再合成月份） */
data class RuleDayRow(val bucketKey: Long, val count: Int, val bytes: Long)
