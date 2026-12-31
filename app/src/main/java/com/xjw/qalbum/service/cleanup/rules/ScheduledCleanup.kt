package com.xjw.qalbum.service.cleanup.rules

import com.xjw.qalbum.analytics.Analytics
import com.xjw.qalbum.analytics.scheduledCleanup
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.dao.RuleStats
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.service.cleanup.PictureDeleteResult
import com.xjw.qalbum.ui.common.formatBytes
import com.xjw.qalbum.ui.common.formatDateTime
import kotlinx.coroutines.flow.first

/**
 * 定时清理：把选中的规则命中的图依次移入回收站。没有文件访问时跳过；关了高级功能时不执行按聊天的规则。
 * [accessError] 是文件访问不可用的原因，[updateSources] 读取聊天里的新消息，[trash] 移入回收站
 */
class ScheduledCleanup(
    private val settings: SettingsRepository,
    private val db: AppDatabase,
    private val accessError: suspend () -> String?,
    private val updateSources: suspend () -> Boolean,
    private val trash: suspend (ids: List<Long>, title: String, linkedVersions: Boolean) -> PictureDeleteResult,
    private val analytics: Analytics? = null,
) {
    /** [parts] 各规则移入的张数，[result] 各规则合计，[skipped] 没有执行的原因，[outdated] 来源没能更新而没执行的规则 */
    data class Summary(
        val bytes: Long = 0, val parts: List<String> = emptyList(), val skipped: String? = null, val result: PictureDeleteResult = PictureDeleteResult(),
        val outdated: List<CleanupRule> = emptyList(),
    ) {
        /** 移入的张数 */
        val moved: Int get() = result.selectedProcessed

        val text: String
            get() {
                if (skipped != null) return "未执行：$skipped"
                val done = when {
                    moved > 0 -> "移入回收站 $moved 张，约 ${formatBytes(bytes)}：" + parts.joinToString("、") + result.leftover()
                    result.skippedCount > 0 || result.partial > 0 -> result.message()
                    else -> "没有符合条件的图片".takeIf { outdated.isEmpty() && !result.stopped }
                }
                val missed = outdated.takeIf { it.isNotEmpty() }?.joinToString("", postfix = "未执行：聊天来源未能更新") { "「${it.title}」" }
                return listOfNotNull("已停止".takeIf { result.stopped }, done, missed).joinToString("；")
            }
    }

    suspend fun run(now: Long = System.currentTimeMillis()): Summary {
        val enabled = settings.scheduledCleanupRules.first()
        val chat = settings.advancedFeatures.first()
        val rules = eligible.filter { it.id in enabled && (chat || it !in CleanupRule.chat) }
        if (rules.isEmpty()) return Summary()
        val summary = accessError()?.let { Summary(skipped = it) } ?: trashAll(rules, now)
        settings.setScheduledCleanupLast("${formatDateTime(now)} · ${summary.text}")
        analytics?.scheduledCleanup(
            rules.size, summary.moved, summary.bytes,
            when {
                summary.skipped != null -> "skipped"
                summary.moved == 0 -> "nothing"
                else -> "ok"
            },
        )
        return summary
    }

    /** 现在执行会移入多少，开启前给用户确认 */
    suspend fun preview(rule: CleanupRule, now: Long = System.currentTimeMillis()): RuleStats =
        db.cleanupRuleDao().stats(RuleSql.stats(rule.where(optionOf(rule), now), rule.scope))

    /** 规则页上选的参数，已不存在时用默认的 */
    private suspend fun optionOf(rule: CleanupRule): Int =
        settings.cleanupRuleParam(rule.id).first()?.takeIf { rule.option(it) != null } ?: rule.defaultOption

    private suspend fun trashAll(rules: List<CleanupRule>, now: Long): Summary {
        val dao = db.cleanupRuleDao()
        var result = PictureDeleteResult()
        var bytes = 0L
        val parts = ArrayList<String>()
        // 上次读取之后又发过的图不能删，先读新消息
        val outdated = rules.filter { it.usesMessages }.takeIf { it.isNotEmpty() && !updateSources() }.orEmpty()
        for (rule in rules - outdated.toSet()) {
            val part = rule.where(optionOf(rule), now)
            val stats = dao.stats(RuleSql.stats(part, rule.scope))
            if (stats.count == 0) continue
            val trashed = trash(dao.ids(RuleSql.ids(part)), rule.title, rule.scope == RuleScope.PICTURE)
            result += trashed
            val done = trashed.selectedProcessed
            if (done > 0) {
                bytes += stats.bytes * done / stats.count
                parts += "${rule.title} $done 张"
            }
            if (trashed.stopped) break
        }
        return Summary(bytes, parts, result = result, outdated = outdated)
    }

    companion object {
        /** 压缩要先看效果，不能定时执行 */
        val eligible: List<CleanupRule> get() = (CleanupRule.listed + CleanupRule.chat).filter { it.action == RuleAction.TRASH }
    }
}
