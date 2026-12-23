package com.xjw.qalbum.data.paging

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/** 网格刷新闸门：用 [hold] 包住批量操作（可重入），期间网格不逐批重排，结束后统一刷新一次（见 IndexedGrid） */
open class RefreshGate {
    private val holds = MutableStateFlow(0)

    val held: Boolean get() = holds.value > 0

    suspend fun awaitOpen() {
        holds.first { it == 0 }
    }

    suspend fun <T> hold(block: suspend () -> T): T {
        holds.update { it + 1 }
        try {
            return block()
        } finally {
            holds.update { it - 1 }
        }
    }
}

/** 正在进行的批量写入（由 StatsCache.hold 登记）。期间各页面最多每 3 秒刷新一次，否则每次提交都重查，看图也会卡住 */
object BulkWrites : RefreshGate() {
    /** 有批量写入时等它结束，最多 3 秒 */
    suspend fun awaitIdle() {
        withTimeoutOrNull(3_000) { awaitOpen() }
    }
}

// 下面两个都是发出一个结果后停一会儿再取，期间的多次失效合并成一次重查；sample 与 debounce 仍会每次都查

/** 批量写入期间放慢 Room 的观察流 */
fun <T> Flow<T>.calmDuringBulkWrites(): Flow<T> = transform { value ->
    emit(value)
    BulkWrites.awaitIdle()
}

/** 最多每 1.5 秒更新一次，首个值立即发出 */
fun <T> Flow<T>.throttle(): Flow<T> = transform { value ->
    emit(value)
    delay(1_500)
}
