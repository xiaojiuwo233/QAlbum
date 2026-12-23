package com.xjw.qalbum.data.preferences

import android.content.Context
import com.xjw.qalbum.data.db.dao.RuleStats

/** 各清理规则上次算出的张数与大小：重开应用后先显示这个，新的算好再换掉 */
class LastRuleStats(context: Context) {
    private val saved = context.getSharedPreferences("rule_stats", Context.MODE_PRIVATE)

    operator fun get(rule: String, option: Int): RuleStats? =
        saved.getString("$rule:$option", null)?.split(':')?.let { (count, bytes) -> RuleStats(count.toInt(), bytes.toLong()) }

    operator fun set(rule: String, option: Int, stats: RuleStats) =
        saved.edit().putString("$rule:$option", "${stats.count}:${stats.bytes}").apply()
}
