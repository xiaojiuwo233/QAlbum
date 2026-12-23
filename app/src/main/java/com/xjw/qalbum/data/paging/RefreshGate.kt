package com.xjw.qalbum.data.paging

import androidx.paging.PagingSource
import androidx.paging.PagingState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/** 网格刷新闸门：用 [hold] 包住批量操作（可重入），期间网格不逐批重排，结束后统一刷新一次 */
class RefreshGate {
    private val holds = MutableStateFlow(0)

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

    /**
     * 包装 Pager 的分页源工厂，每个 Pager 调一次。首代照常加载，之后每代在闸门关着时等待，
     * 批量写入期间也放慢（见 [BulkWrites]）
     */
    fun <T : Any> gated(create: () -> PagingSource<Int, T>): () -> PagingSource<Int, T> {
        var first = true
        val shown = PagerShown()
        return {
            GatedPagingSource(if (first) null else this, shown, create).also { first = false }
        }
    }
}

/** 这个 Pager 是否已经显示过内容；没显示过的不等批量写入 */
internal class PagerShown {
    @Volatile var value = false
}

/** 正在进行的批量写入（由 StatsCache.hold 登记）。期间各页面最多每 [REFRESH_MS] 刷新一次，否则每次提交都重查，看图也会卡住 */
object BulkWrites {
    private val holds = MutableStateFlow(0)

    const val REFRESH_MS = 3_000L

    val active: Boolean get() = holds.value > 0

    suspend fun <T> hold(block: suspend () -> T): T {
        holds.update { it + 1 }
        try {
            return block()
        } finally {
            holds.update { it - 1 }
        }
    }

    /** 有批量写入时等它结束，最多 [timeoutMs] */
    suspend fun awaitIdle(timeoutMs: Long = REFRESH_MS) {
        if (holds.value == 0) return
        withTimeoutOrNull(timeoutMs) { holds.first { it == 0 } }
    }
}

/** 批量写入期间放慢 Room 的观察流：发出一个结果后停一会儿再取，期间的多次失效合并成一次重查 */
fun <T> Flow<T>.calmDuringBulkWrites(): Flow<T> = transform { value ->
    emit(value)
    BulkWrites.awaitIdle()
}

/** 包装 Room 的分页源：闸门关着时新一代先不加载，网格保持原样，打开后再按当时的数据加载 */
internal class GatedPagingSource<T : Any>(
    private val gate: RefreshGate?,
    private val shown: PagerShown,
    private val create: () -> PagingSource<Int, T>,
) : PagingSource<Int, T>() {
    private var delegate: PagingSource<Int, T>? = null

    init {
        registerInvalidatedCallback { synchronized(this) { delegate }?.invalidate() }
    }

    override val jumpingSupported: Boolean get() = true

    override fun getRefreshKey(state: PagingState<Int, T>): Int? =
        state.anchorPosition?.let { maxOf(0, it - state.config.initialLoadSize / 2) }

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, T> {
        gate?.awaitOpen()
        // 已经显示过内容的等一会儿再查，滚动加载更多不等
        if (params is LoadParams.Refresh && shown.value) BulkWrites.awaitIdle()
        return source().load(params).also { if (it is LoadResult.Page) shown.value = true }
    }

    private fun source(): PagingSource<Int, T> = synchronized(this) {
        delegate ?: create().also { created ->
            delegate = created
            created.registerInvalidatedCallback { invalidate() }
            if (invalid) created.invalidate()
        }
    }
}
