package com.xjw.qalbum.service.demo

import com.xjw.qalbum.data.db.dao.QqOriginDetails
import com.xjw.qalbum.data.db.dao.QqSourceFacet
import com.xjw.qalbum.data.preferences.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** 演示模式：图片换成示意图，聊天名称与图片目录换成虚构的，改动或带出图片的操作都不执行 */
class DemoMode(private val settings: SettingsRepository, scope: CoroutineScope) {
    // null 表示设置还没读出来
    private val state = MutableStateFlow<Boolean?>(null)

    init {
        scope.launch { settings.demoMode.collect { state.value = it } }
    }

    val enabled: StateFlow<Boolean> = state.map { it == true }.stateIn(scope, SharingStarted.Eagerly, false)

    /** 同 [enabled]，但读出设置后才发值，避免先闪一下真名 */
    val known: Flow<Boolean> = state.filterNotNull()

    val isOn: Boolean get() = state.value == true

    /** 读图片前调用，等设置读出来，避免先露出真图 */
    suspend fun current(): Boolean = known.first()

    suspend fun set(on: Boolean) = settings.setDemoMode(on)

    private val _blocked = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** 拦下了一次操作 */
    val blocked: SharedFlow<Unit> = _blocked.asSharedFlow()

    /** 改动图片前调用，演示模式下拦下并返回 true */
    fun blocks(): Boolean {
        if (!isOn) return false
        _blocked.tryEmit(Unit)
        return true
    }

    fun facets(source: Flow<List<QqSourceFacet>>): Flow<List<QqSourceFacet>> =
        combine(source, known) { list, on -> if (on) list.map(DemoNames::facet) else list }

    fun facet(source: Flow<QqSourceFacet?>): Flow<QqSourceFacet?> =
        combine(source, known) { facet, on -> if (on) facet?.let(DemoNames::facet) else facet }

    fun origins(source: Flow<List<QqOriginDetails>>): Flow<List<QqOriginDetails>> =
        combine(source, known) { list, on -> if (on) list.map(DemoNames::origin) else list }
}
