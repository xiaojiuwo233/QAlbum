package com.xjw.qalbum.service.indexer.transport

import com.topjohnwu.superuser.CallbackList
import com.topjohnwu.superuser.Shell
import com.xjw.qalbum.access.ShizukuShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.IOException
import java.util.concurrent.Executor

/** 执行一条命令，逐行输出。命令没能执行或被杀时抛 [IOException]，不能当成空输出，否则会误判为目录全部消失 */
fun interface StreamingShell {
    fun stream(cmd: String): Flow<String>
}

/** find 遇到不存在或读不了的路径时返回 1，已输出的部分仍然有效；只有没能执行（126、127、-1）与被信号杀死（128 起）算失败 */
private fun checkShellExit(code: Int, cmd: String) {
    if (code == 0 || code == 1) return
    throw IOException("shell 命令异常退出(code=$code): ${cmd.take(160)}")
}

class RootStreamingShell : StreamingShell {

    override fun stream(cmd: String): Flow<String> = callbackFlow {
        val callback = object : CallbackList<String>(Executor { it.run() }) {
            override fun onAddElement(line: String) {
                // 缓冲满时阻塞，形成背压
                trySendBlocking(line)
            }
        }
        // 异步执行，取消时能立即返回；已提交的命令无法中止，之后的输出丢弃
        Shell.cmd(cmd).to(callback).submit { result ->
            val failure = runCatching { checkShellExit(result.code, cmd) }.exceptionOrNull()
            close(failure)
        }
        awaitClose()
    }.flowOn(Dispatchers.IO)
}

class ShizukuStreamingShell : StreamingShell {

    override fun stream(cmd: String): Flow<String> = flow {
        val process = ShizukuShell.newProcess(arrayOf("sh", "-c", cmd))
            ?: throw IOException("Shizuku newProcess 不可用，无法执行 shell 命令")
        try {
            process.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) emit(line)
            }
            checkShellExit(process.waitFor(), cmd)
        } finally {
            try {
                process.destroy()
            } catch (_: Throwable) {
            }
        }
    }.flowOn(Dispatchers.IO)
}
