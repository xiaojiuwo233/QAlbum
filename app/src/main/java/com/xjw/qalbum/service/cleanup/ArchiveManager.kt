package com.xjw.qalbum.service.cleanup

import com.xjw.qalbum.analytics.Analytics
import com.xjw.qalbum.analytics.archived
import com.xjw.qalbum.data.db.AppDatabase
import com.xjw.qalbum.data.db.ArchiveSql
import com.xjw.qalbum.data.db.dao.QqArchiveCounts
import com.xjw.qalbum.data.db.dao.QqScopeIds
import com.xjw.qalbum.data.db.dao.QqScopeSql
import com.xjw.qalbum.data.paging.gridIndex
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.domain.model.SourceSort
import com.xjw.qalbum.domain.model.TimelineSection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * 归档：归档的图片任何清理都不会删除，默认只在归档页显示。总是连同同一张图的其他版本一起。
 * 不显示时行的 `status` 为 archived，图库、来源与规则都看不到；设为照常显示时保持原状态
 */
class ArchiveManager(
    private val db: AppDatabase,
    private val settings: SettingsRepository,
    private val appScope: CoroutineScope,
    private val analytics: Analytics? = null,
) {
    private val images = db.imageDao()

    /** 归档页查询用的状态，随设置变化 */
    val pageStatuses: Flow<List<String>> = settings.archiveVisible.map(::statusesOf)

    /** 启动时与设置切换后，让数据库与设置一致 */
    fun start() {
        appScope.launch {
            settings.archiveVisible.collect { visible ->
                runCatching { sync(visible) }.onFailure { Timber.w(it, "Archive sync failed") }
            }
        }
    }

    /** 归档页看图左右滑动的顺序 */
    suspend fun orderedIds(sort: SourceSort): List<Long> =
        db.gridIndex(ArchiveSql.index(pageStatuses.first(), sort)) { 0L to TimelineSection.Size(0, Long.MAX_VALUE) }.ids.asList()

    /** 归档这些图，返回张数。[from] 是入口，供统计用，自动归档不传 */
    suspend fun archive(ids: Collection<Long>, from: String? = null): Int = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext 0
        images.archive(ids.distinct(), hidden = !settings.archiveVisible.first())
        from?.let { analytics?.archived(it, add = true, count = ids.size) }
        ids.size
    }

    suspend fun unarchive(ids: Collection<Long>, from: String? = null): Int = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext 0
        images.unarchive(ids.distinct())
        from?.let { analytics?.archived(it, add = false, count = ids.size) }
        ids.size
    }

    /** 补齐家族并按设置统一隐藏或显示；扫描结束、设置切换时调用，可重复执行 */
    suspend fun sync(visible: Boolean? = null) = withContext(Dispatchers.IO) {
        val changed = images.syncArchive(hidden = !(visible ?: settings.archiveVisible.first()))
        if (changed > 0) Timber.i("Archive sync: $changed rows updated")
    }

    /** 按来源范围归档前的统计 */
    suspend fun scopeCounts(scope: QqScopeIds): QqArchiveCounts = withContext(Dispatchers.IO) {
        db.qqSourceDao().queryArchiveCounts(QqScopeSql.archiveCounts(scope))
    }

    /** 归档一个来源范围里的全部图片与缩略图，共用的也归档。分块提交，返回张数 */
    suspend fun archiveScope(scope: QqScopeIds, onProgress: ((done: Int, total: Int) -> Unit)? = null): Int =
        withContext(Dispatchers.IO) {
            // 总数只用来显示进度，不显示时不必统计
            val total = if (onProgress == null) 0 else scopeCounts(scope).run { images + thumbs }
            val hidden = !settings.archiveVisible.first()
            val sources = db.qqSourceDao()
            var done = 0
            var afterId = 0L
            onProgress?.invoke(0, total)
            while (true) {
                val page = sources.queryIds(QqScopeSql.archiveIds(scope, afterId, SCOPE_PAGE))
                if (page.isEmpty()) break
                images.archive(page, hidden)
                done += page.size
                afterId = page.last()
                onProgress?.invoke(done.coerceAtMost(total), total)
            }
            if (done > 0) analytics?.archived("chat_scope", add = true, count = done)
            done
        }

    /** 把自动归档名单里各范围还没归档的图片归档，返回张数。读取来源与扫描结束后执行，分类还没建好的下次再补 */
    suspend fun applyAutoArchive(): Int = withContext(Dispatchers.IO) {
        val sources = db.qqSourceDao()
        var total = 0
        for (entry in sources.autoArchiveEntries()) {
            val conversation = if (entry.conversationKey.isEmpty()) null else sources.facetId(0, entry.conversationKey) ?: continue
            val sender = if (entry.senderKey.isEmpty()) null else sources.facetId(1, entry.senderKey) ?: continue
            if (conversation == null && sender == null) continue
            total += archiveScope(QqScopeIds(conversation, sender))
        }
        if (total > 0) Timber.i("Auto archive: %d rows", total)
        total
    }

    companion object {
        private const val SCOPE_PAGE = 400

        fun statusesOf(visible: Boolean): List<String> = if (visible) listOf("active", "thumbnail_trash") else listOf("archived")
    }
}
