package com.xjw.qalbum.fileops

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException

/**
 * 暂停别人数据库的 WAL checkpoint：在 `-shm` 的几个锁字节上加共享锁，不写任何内容。
 *
 * - checkpoint 需要 CKPT 锁的排他锁，拿不到就返回 SQLITE_BUSY：主库文件不变，写入继续追加到 WAL；
 * - WAL 从头开始需要 READ1–4 的排他锁，占住 READ1 后只能继续追加；
 * - 占住 DMS，期间新打开的连接不会重建 `-shm`。
 *
 * 锁字节的布局是固定的：120 起依次为 WRITE、CKPT、RECOVER、READ0–4，128 为 DMS。进程退出时锁自动释放。
 */
class WalCheckpointPin private constructor(
    private val file: RandomAccessFile,
    private val locks: List<FileLock>,
) : Closeable {

    override fun close() {
        locks.forEach { runCatching { it.release() } }
        runCatching { file.close() }
    }

    companion object {
        const val CKPT_LOCK_BYTE = 121L
        const val READ1_LOCK_BYTE = 124L
        const val DMS_LOCK_BYTE = 128L

        /** 在 [timeoutMs] 内拿到三把锁就返回，否则为 null */
        fun acquire(shm: File, timeoutMs: Long): WalCheckpointPin? {
            val file = RandomAccessFile(shm, "r")
            val channel = file.channel
            val deadline = System.nanoTime() + timeoutMs * 1_000_000
            try {
                while (true) {
                    val locks = ArrayList<FileLock>(3)
                    for (byte in longArrayOf(CKPT_LOCK_BYTE, READ1_LOCK_BYTE, DMS_LOCK_BYTE)) {
                        locks += channel.tryLock(byte, 1, true) ?: break
                    }
                    if (locks.size == 3) return WalCheckpointPin(file, locks)
                    locks.forEach { it.release() }
                    if (System.nanoTime() > deadline) break
                    Thread.sleep(50)
                }
            } catch (_: OverlappingFileLockException) {
                // 本进程已锁着同一个文件，按没拿到处理
            } catch (e: Exception) {
                file.close()
                throw e
            }
            file.close()
            return null
        }
    }
}
