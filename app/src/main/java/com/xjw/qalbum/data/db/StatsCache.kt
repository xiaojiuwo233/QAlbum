package com.xjw.qalbum.data.db

import com.xjw.qalbum.data.paging.BulkWrites
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 统计查询的缓存：结果记下算它时的数据版本，数据没变就不再查，页面打开时先给缓存值。
 *
 * - 同一时间只跑一个查询，只算有页面在看的；写入停下 [QUIET_MS] 后再算；
 * - [hold] 期间已有结果的先不算，数据库留给清理用，结束后补算；还没算过的照算。
 */
class StatsCache(db: AppDatabase, private val scope: CoroutineScope) {

    private class Slot(val key: String) {
        val value = MutableStateFlow<Any?>(null)
        @Volatile var version = -1L

        /** 正在看的页面各自的查询，离开就拿掉 */
        val watchers = CopyOnWriteArrayList<suspend () -> Any>()
    }

    /** 按第一次订阅的先后算，页面上从上往下出数字 */
    private val slots = LinkedHashMap<String, Slot>()
    private val version = MutableStateFlow(0L)
    private val holds = MutableStateFlow(0)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var quiet: Job? = null

    init {
        // 在后台监听。addObserver 会在当前线程打开数据库，启动时用它就成了在主线程里升级
        scope.launch {
            var listening = false
            db.invalidationTracker.createFlow(*TABLES).collect {
                if (!listening) {
                    // 第一次是初始状态，之后的写入都收得到，可以开始算了
                    listening = true
                    launch { for (signal in wake) refreshStale() }
                    return@collect
                }
                version.update { it + 1 }
                // 每次写入都重新计时
                quiet?.cancel()
                quiet = launch {
                    delay(QUIET_MS)
                    wake.trySend(Unit)
                }
            }
        }
    }

    /** [key] 对应查询的结果：先给缓存值，数据变过就算好再给。[query] 要用一次性查询，Room 的 Flow 会在每次写入时各自重查 */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> observe(key: String, query: suspend () -> T): Flow<T> {
        val slot = synchronized(slots) { slots.getOrPut(key) { Slot(key) } }
        return slot.value
            .onStart {
                slot.watchers += query
                if (slot.version != version.value) wake.trySend(Unit)
            }
            .onCompletion { slot.watchers -= query }
            .filter { it != null }
            .map { it as T }
    }

    /** [key] 有没有算过的结果，可能已过期 */
    fun has(key: String): Boolean = synchronized(slots) { slots[key] }?.value?.value != null

    /** 执行 [block] 期间暂停统计，可嵌套 */
    suspend fun <T> hold(block: suspend () -> T): T {
        holds.update { it + 1 }
        try {
            return BulkWrites.hold(block)
        } finally {
            holds.update { it - 1 }
            wake.trySend(Unit)
        }
    }

    /** 逐个算有页面在看、已经过期的结果 */
    private suspend fun refreshStale() {
        val pending = synchronized(slots) { slots.values.filter { it.version != version.value } }
        for (slot in pending) {
            val query = slot.watchers.firstOrNull() ?: continue
            val target = version.value
            if (slot.version == target) continue
            // 暂停期间只算还没有结果的
            val missing = slot.value.value == null
            if (holds.value > 0 && !missing) continue
            val started = System.currentTimeMillis()
            val result = try {
                if (missing) query() else cancellableByHold { query() } ?: return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "统计查询失败")
                continue
            }
            slot.version = target
            slot.value.value = result
            Timber.i("Stats refreshed in %d ms: %s", System.currentTimeMillis() - started, slot.key.take(80))
        }
    }

    /** 执行 [block]，期间有人 [hold] 就取消并返回 null */
    private suspend fun <T> cancellableByHold(block: suspend () -> T): T? = coroutineScope {
        val work = async { block() }
        val watcher = launch {
            holds.first { it > 0 }
            work.cancel()
        }
        try {
            work.await()
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            null
        } finally {
            watcher.cancel()
        }
    }

    companion object {
        /** 有缓存时在 [StatsCache.hold] 里执行，没有就直接执行 */
        suspend fun <T> StatsCache?.holding(block: suspend () -> T): T = if (this == null) block() else hold(block)

        /** 统计依赖的表 */
        val TABLES = arrayOf("images", "qq_image_contexts", "qq_origins", "qq_source_cache", "qq_preview_checks")

        private const val QUIET_MS = 800L
    }
}
