package com.xjw.qalbum.ui.cleanup

import com.xjw.qalbum.data.paging.RefreshGate
import com.xjw.qalbum.service.demo.DemoMode
import com.xjw.qalbum.service.work.BackgroundTasks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicInteger

/** 批量操作的状态，页面重建后仍要保留，由清理页根部显示 */
internal object CleanupOpState {
    private val busyCount = AtomicInteger(0)

    val busy = MutableStateFlow(false)
    val purgeProgress = MutableStateFlow<PurgeProgress?>(null)
    val message = MutableStateFlow<String?>(null)

    fun pushBusy() {
        busy.value = busyCount.incrementAndGet() > 0
    }

    fun popBusy() {
        busy.value = busyCount.decrementAndGet() > 0
    }
}

data class PurgeProgress(val done: Int, val total: Int, val label: String)

/** 在应用范围里执行，离开页面也继续；异常转成提示。演示模式下不执行 */
internal fun CoroutineScope.launchCleanupOp(label: String, demo: DemoMode, block: suspend CoroutineScope.() -> Unit) {
    if (demo.blocks()) return
    launch {
        CleanupOpState.pushBusy()
        try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.e(t, "%s 失败", label)
            CleanupOpState.message.value = "$label 失败：${t.message ?: t.javaClass.simpleName}"
        } finally {
            CleanupOpState.popBusy()
        }
    }
}

/** 登记为后台任务，并在 [state] 显示进度；[gate] 期间网格不变 */
internal suspend fun <T> BackgroundTasks.withProgress(
    label: String,
    total: Int,
    gate: RefreshGate? = null,
    state: MutableStateFlow<PurgeProgress?> = CleanupOpState.purgeProgress,
    unit: String = "张",
    block: suspend (report: (done: Int, total: Int) -> Unit) -> T,
): T = track(label, cancellable = false) { handle ->
    val report = { done: Int, all: Int ->
        state.value = PurgeProgress(done, all, "正在$label…")
        handle.update("已处理 $done / $all $unit", done.toLong(), all.toLong())
    }
    report(0, total)
    try {
        if (gate == null) block(report) else gate.hold { block(report) }
    } finally {
        state.value = null
    }
}
