package com.xjw.qalbum.ui.sources

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xjw.qalbum.access.ChatFeatures
import com.xjw.qalbum.data.db.dao.QqFacetKindCount
import com.xjw.qalbum.data.db.dao.QqSourceFacet
import com.xjw.qalbum.data.db.dao.QqSourceSummary
import com.xjw.qalbum.data.db.entity.QqAutoArchiveEntity
import com.xjw.qalbum.data.db.entity.QqSourceAccountEntity
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.domain.model.SourceFacetOrder
import com.xjw.qalbum.qq.QqSourceRepository
import com.xjw.qalbum.service.demo.DemoMode
import com.xjw.qalbum.service.demo.DemoNames
import com.xjw.qalbum.data.paging.calmDuringBulkWrites
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class SourceTab(val label: String, val kind: Int, val chatType: Int) {
    GROUPS("群聊", kind = 0, chatType = 2),
    PRIVATE("私聊", kind = 0, chatType = 1),
    SENDERS("发送人", kind = 1, chatType = -1),
}

enum class SourceKind(val arg: String) {
    CONVERSATION("conversation"),
    SENDER("sender"),
    ALL("all"),
}

data class SourceBrowseTarget(val kind: SourceKind, val key: String) {
    companion object {
        val All = SourceBrowseTarget(SourceKind.ALL, "all")

        fun fromArgs(kind: String?, key: String?): SourceBrowseTarget {
            val resolved = SourceKind.entries.firstOrNull { it.arg == kind } ?: SourceKind.ALL
            return if (resolved == SourceKind.ALL || key.isNullOrBlank()) All else SourceBrowseTarget(resolved, key)
        }
    }
}

/** QQ 来源首页。读取要 Root，Shizuku 方式下只能浏览以前读过的 */
class QqSourcesViewModel(
    val repository: QqSourceRepository,
    private val settings: SettingsRepository,
    chatFeatures: ChatFeatures,
    demo: DemoMode,
) : ViewModel() {
    init {
        repository.startFacetCache()
    }

    val canRead: StateFlow<Boolean> = chatFeatures.canRead
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val tab = MutableStateFlow(SourceTab.GROUPS)
    val search = MutableStateFlow("")

    val order: StateFlow<SourceFacetOrder> = settings.qqSourceFacetOrder
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SourceFacetOrder.BYTES)

    val summary: StateFlow<QqSourceSummary?> = repository.dao.observeSummary().calmDuringBulkWrites()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** null 表示正在读取，不能当成没有读取过 */
    val accounts: StateFlow<List<QqSourceAccountEntity>?> = repository.dao.observeAccounts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val tabCounts: StateFlow<Map<SourceTab, Int>> = repository.dao.observeFacetKindCounts().calmDuringBulkWrites()
        .map { rows -> SourceTab.entries.associateWith { tab -> rows.countFor(tab) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    private data class FacetQuery(val tab: SourceTab, val search: String, val order: SourceFacetOrder, val demo: Boolean)

    val facets: StateFlow<List<QqSourceFacet>?> =
        combine(tab, search.debounce { if (it.isBlank()) 0L else 180L }, order, demo.known) { t, q, o, d -> FacetQuery(t, q.trim(), o, d) }
            .distinctUntilChanged()
            .flatMapLatest { (t, q, o, d) ->
                if (d) {
                    // 演示模式按假名搜索与排序
                    repository.dao.observeFacets(t.kind, t.chatType, "", o.ordinal)
                        .map { DemoNames.facetList(it, q, byName = o == SourceFacetOrder.NAME) }
                } else {
                    repository.dao.observeFacets(t.kind, t.chatType, q, o.ordinal)
                }.calmDuringBulkWrites()
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val progress = repository.progress
    val message = repository.message
    val report = repository.report
    val sourcesComplete = repository.sourcesComplete
    val sourcesProblem = repository.sourcesProblem

    /** QQ 正在写数据库、没读成，询问是否强制停止 */
    val forceStopOffer = repository.forceStopOffer

    fun selectTab(next: SourceTab) {
        if (tab.value == next) return
        search.value = ""
        tab.value = next
    }

    fun setOrder(next: SourceFacetOrder) {
        viewModelScope.launch { settings.setQqSourceFacetOrder(next) }
    }

    val autoArchive: StateFlow<List<QqAutoArchiveEntity>> = combine(repository.dao.observeAutoArchive(), demo.known) { list, on ->
        if (on) list.map { it.copy(label = DemoNames.autoArchiveLabel(it)) } else list
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun removeAutoArchive(entry: QqAutoArchiveEntity) {
        viewModelScope.launch { repository.dao.removeAutoArchive(entry.conversationKey, entry.senderKey) }
    }

    val autoRefresh: StateFlow<Boolean> = settings.qqAutoRefresh
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun setAutoRefresh(enabled: Boolean) {
        viewModelScope.launch { settings.setQqAutoRefresh(enabled) }
    }

    /** 距上次超过一周时从头读 */
    fun refresh() {
        repository.refresh()
    }

    /** 从头读取，发现 QQ 里删掉的消息 */
    fun refreshFull() {
        repository.refresh(full = true)
    }
    fun cancel() = repository.cancel()
    fun clearIndex() = repository.clear()
    fun acknowledgeMessage() = repository.acknowledgeMessage()
    fun forceStopAndRefresh() = repository.forceStopAndRefresh()
    fun dismissForceStop() = repository.dismissForceStop()
}

private fun List<QqFacetKindCount>.countFor(tab: SourceTab): Int =
    filter { it.kind == tab.kind && (tab.chatType < 0 || it.chatType == tab.chatType || (tab == SourceTab.GROUPS && it.chatType == 3)) }.sumOf { it.count }
