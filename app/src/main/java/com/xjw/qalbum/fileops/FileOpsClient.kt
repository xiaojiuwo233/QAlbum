package com.xjw.qalbum.fileops

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.os.SystemClock
import com.topjohnwu.superuser.ipc.RootService
import com.xjw.qalbum.BuildConfig
import com.xjw.qalbum.access.DirectFileAccess
import com.xjw.qalbum.domain.model.AccessMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** binder 调用超时，特权进程可能卡在存储上，按连接断开处理 */
class BinderCallTimeoutException(message: String) : RemoteException(message)

/** 超时的调用无法中断，在这里等它自然返回 */
private val abandonedCallScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/** 文件服务的连接，用完要 [close] */
class BoundFileOps(
    val ops: IFileOps,
    private val unbinder: () -> Unit,
) {
    private val closed = AtomicBoolean(false)

    fun close() {
        if (closed.compareAndSet(false, true)) unbinder()
    }

    /** 带超时的调用，超时抛 [BinderCallTimeoutException]；迟到的结果由 [onAbandoned] 清理，如关闭描述符 */
    suspend fun <T> callWithTimeout(
        timeoutMs: Long = CALL_TIMEOUT_MS,
        onAbandoned: ((T) -> Unit)? = null,
        block: (IFileOps) -> T,
    ): T {
        val deferred = abandonedCallScope.async { runCatching { block(ops) } }
        val result = try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } catch (ce: CancellationException) {
            abandon(deferred, onAbandoned)
            throw ce
        }
        if (result == null) {
            abandon(deferred, onAbandoned)
            throw BinderCallTimeoutException("binder 调用超过 ${timeoutMs}ms 未回复")
        }
        return result.getOrThrow()
    }

    private fun <T> abandon(deferred: Deferred<Result<T>>, onAbandoned: ((T) -> Unit)?) {
        if (onAbandoned == null) return
        abandonedCallScope.launch {
            runCatching { deferred.await().getOrNull()?.let(onAbandoned) }
        }
    }

    companion object {
        /** 大批量的调用可以放宽 */
        const val CALL_TIMEOUT_MS = 30_000L
    }
}

/**
 * 绑定特权文件服务：Root 用 [RootService]，Shizuku 用 UserService；失败或超时返回 null，由调用方改用 shell。
 * 连接按引用计数共用：同一个 Shizuku 服务只有一个进程，各自解绑会把别人在用的一起关掉。
 * 直接访问在应用进程里执行，不用绑定
 */
class FileOpsClient(private val context: Context, private val direct: DirectFileAccess) {

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 同时绑定时排队，后来的复用刚建好的连接 */
    private val bindMutex = Mutex()

    /** 保护 [sharedByMode] 与引用计数 */
    private val stateLock = Any()

    /** 切换访问方式后旧任务可能还在用原来的连接，所以按方式分开 */
    private val sharedByMode = mutableMapOf<AccessMode, SharedBinding>()

    /** [refCount] 是没关闭的句柄数，归零后过一会儿才解绑 */
    private class SharedBinding(
        val mode: AccessMode,
        val ops: IFileOps,
        private val unbind: () -> Unit,
    ) {
        var refCount = 1

        /** 最近一次归零的时间（uptimeMillis） */
        var idleSince = 0L
        private val unbound = AtomicBoolean(false)

        fun unbindOnce() {
            if (unbound.compareAndSet(false, true)) unbind()
        }
    }

    suspend fun bind(mode: AccessMode): BoundFileOps? =
        if (mode == AccessMode.DIRECT) BoundFileOps(direct.ops) {} else bindMutex.withLock { bindService(mode) }

    private suspend fun bindService(mode: AccessMode): BoundFileOps? {
        var before: SharedBinding? = null
        var stale: SharedBinding? = null
        synchronized(stateLock) {
            val cur = sharedByMode[mode]
            if (cur != null && cur.mode == mode && cur.ops.asBinder().pingBinder()) {
                cur.refCount++
                return BoundFileOps(cur.ops) { release(cur) }
            }
            // 记住旧连接，用来识别本次新建的
            before = cur
            if (cur != null) {
                sharedByMode.remove(mode)
                stale = cur
            }
        }
        // 旧连接已断开，之后关闭旧句柄不能影响新连接
        stale?.unbindOnce()
        val binding = try {
            withTimeoutOrNull(BIND_TIMEOUT_MS) {
                // 要在主线程调用
                withContext(Dispatchers.Main.immediate) {
                    if (mode == AccessMode.ROOT) bindRoot() else bindShizuku()
                }
            }
        } catch (ce: CancellationException) {
            // 取消要继续抛出，不能当成绑定失败
            releaseOrphan(mode, before)
            throw ce
        } catch (t: Throwable) {
            Timber.w(t, "FileOpsClient: bind($mode) failed")
            releaseOrphan(mode, before)
            null
        }
        if (binding == null) {
            // 回调可能已登记连接但结果被丢弃，一并回收
            releaseOrphan(mode, before)
            return null
        }
        return BoundFileOps(binding.ops) { release(binding) }
    }

    private suspend fun bindRoot(): SharedBinding? = suspendCancellableCoroutine { cont ->
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val ops = binder?.let { IFileOps.Stub.asInterface(it) }
                if (ops == null || !cont.isActive) {
                    unbindRootSafely(this)
                    // 立即返回失败，不等到超时
                    if (cont.isActive) cont.resume(null)
                    return
                }
                // 先登记再返回：结果被取消丢弃时，连接也能被回收
                val binding = SharedBinding(AccessMode.ROOT, ops) { unbindRootSafely(this) }
                synchronized(stateLock) { sharedByMode[AccessMode.ROOT] = binding }
                cont.resume(binding) { _, value, _ -> release(value) }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                // 进行中的调用会抛 DeadObjectException，下次绑定时重建
            }
        }
        cont.invokeOnCancellation { unbindRootSafely(conn) }
        RootService.bind(Intent(context, RootFileOpsService::class.java), conn)
    }

    private suspend fun bindShizuku(): SharedBinding? = suspendCancellableCoroutine { cont ->
        val args = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, FileOpsUserService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("fileops")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                // Shizuku 会通知登记过的所有连接，没连上的旧连接也在内；这时解绑会关掉刚启动的新服务
                if (!cont.isActive) return
                val ops = binder
                    ?.takeIf { it.pingBinder() }
                    ?.let { IFileOps.Stub.asInterface(it) }
                if (ops == null) {
                    unbindShizukuSafely(args, this)
                    cont.resume(null)
                    return
                }
                val binding = SharedBinding(AccessMode.SHIZUKU, ops) { unbindShizukuSafely(args, this) }
                synchronized(stateLock) { sharedByMode[AccessMode.SHIZUKU] = binding }
                cont.resume(binding) { _, value, _ -> release(value) }
            }

            override fun onServiceDisconnected(name: ComponentName?) {}
        }
        cont.invokeOnCancellation { unbindShizukuSafely(args, conn) }
        Shizuku.bindUserService(args, conn)
    }

    /** 引用计数减一。归零后过一会儿再解绑，接连的操作不必每次重启特权进程（Shizuku 每次要两三秒） */
    private fun release(binding: SharedBinding) {
        synchronized(stateLock) {
            if (binding.refCount <= 0) return
            binding.refCount--
            if (binding.refCount > 0) return
            binding.idleSince = SystemClock.uptimeMillis()
        }
        mainHandler.postDelayed({ retireIfIdle(binding) }, IDLE_RELEASE_MS)
    }

    /** 期间没人再用才解绑 */
    private fun retireIfIdle(binding: SharedBinding) {
        synchronized(stateLock) {
            if (binding.refCount > 0) return
            if (SystemClock.uptimeMillis() - binding.idleSince < IDLE_RELEASE_MS - 50) return
            if (sharedByMode[binding.mode] === binding) sharedByMode.remove(binding.mode)
        }
        binding.unbindOnce()
    }

    /** 回收已登记但结果没送达的连接 */
    private fun releaseOrphan(mode: AccessMode, before: SharedBinding?) {
        val orphan = synchronized(stateLock) { sharedByMode[mode]?.takeIf { it !== before } }
        if (orphan != null) release(orphan)
    }

    private fun unbindRootSafely(conn: ServiceConnection) {
        mainHandler.post {
            try {
                RootService.unbind(conn)
            } catch (t: Throwable) {
                Timber.w(t, "RootService.unbind failed")
            }
        }
    }

    private fun unbindShizukuSafely(args: Shizuku.UserServiceArgs, conn: ServiceConnection) {
        mainHandler.post {
            try {
                Shizuku.unbindUserService(args, conn, true)
            } catch (t: Throwable) {
                Timber.w(t, "Shizuku.unbindUserService failed")
            }
        }
    }

    companion object {
        private const val BIND_TIMEOUT_MS = 5_000L

        private const val IDLE_RELEASE_MS = 15_000L
    }
}
