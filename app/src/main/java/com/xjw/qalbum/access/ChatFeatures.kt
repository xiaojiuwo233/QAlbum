package com.xjw.qalbum.access

import com.xjw.qalbum.data.db.dao.QqSourceDao
import com.xjw.qalbum.data.preferences.SettingsRepository
import com.xjw.qalbum.domain.model.AccessMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** 高级功能（读取 QQ 数据库）是否可用。只能在 Root 方式下开启；以前读过来源的，切到 Shizuku 后仍可浏览与清理 */
class ChatFeatures(settings: SettingsRepository, sources: QqSourceDao) {
    private val enabled: Flow<Boolean> = settings.advancedFeatures.distinctUntilChanged()

    /** 能读取聊天来源 */
    val canRead: Flow<Boolean> = combine(enabled, settings.accessMode) { on, mode -> on && mode == AccessMode.ROOT }
        .distinctUntilChanged()

    /** 是否显示聊天来源的入口 */
    val available: Flow<Boolean> = combine(enabled, canRead, sources.observeAccounts().map { it.isNotEmpty() }) { on, root, read ->
        on && (root || read)
    }.distinctUntilChanged()
}
