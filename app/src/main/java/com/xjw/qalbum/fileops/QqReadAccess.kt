package com.xjw.qalbum.fileops

import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Root 进程访问 QQ 数据库：只列目录、读状态、只读打开与加共享锁，不改动任何内容。解密在应用进程里对私有副本进行 */
internal object QqReadAccess {
    private val accountPattern = Regex("[0-9a-f]{32}")
    private val uidPattern = Regex("[0-9]+###(u_[A-Za-z0-9_-]{8,64})")
    private val databases = listOf("nt_msg.db", "group_info.db", "profile_info.db")
    private val files = databases.flatMap { listOf(it, "$it-wal", "$it-shm") }

    private fun root(userId: Int): File {
        check(Process.myUid() == 0) { "图片来源需要 Root 权限" }
        require(userId in 0..999)
        return File("/data/user/$userId/com.tencent.mobileqq")
    }

    fun catalog(userId: Int): String {
        val base = root(userId)
        val directory = File(base, "files/uid")
        val entries = directory.listFiles() ?: error("QQ 账号目录不可读")
        val accounts = JSONArray()
        entries.sortedBy { it.name }.forEach { file ->
            val uid = uidPattern.matchEntire(file.name)?.groupValues?.get(1) ?: return@forEach
            fun md5(value: String) = MessageDigest.getInstance("MD5").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
            val account = md5(md5(uid) + "nt_kernel")
            if (File(base, "databases/nt_db/nt_qq_$account/nt_msg.db").isFile) {
                accounts.put(JSONObject().put("account", account).put("uid", uid))
            }
        }
        return accounts.toString()
    }

    private fun source(userId: Int, account: String, name: String): File {
        val base = root(userId)
        require(accountPattern.matches(account) && name in files)
        val expected = File(base.canonicalFile, "databases/nt_db/nt_qq_$account/$name")
        require(expected.canonicalPath == expected.absolutePath) { "QQ 数据库路径包含符号链接" }
        return expected
    }

    fun state(userId: Int, account: String): String {
        val result = JSONObject()
        files.forEach { name ->
            val file = source(userId, account, name)
            val stat = try {
                Os.lstat(file.path)
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.ENOENT) throw e
                null
            }
            if (stat == null) result.put(name, JSONObject.NULL) else {
                require(OsConstants.S_ISREG(stat.st_mode)) { "QQ 数据库不是普通文件" }
                val modified = if (Build.VERSION.SDK_INT >= 27) "${stat.st_mtim.tv_sec}:${stat.st_mtim.tv_nsec}" else stat.st_mtime.toString()
                val changed = if (Build.VERSION.SDK_INT >= 27) "${stat.st_ctim.tv_sec}:${stat.st_ctim.tv_nsec}" else stat.st_ctime.toString()
                val state = JSONObject().put("size", stat.st_size).put("inode", stat.st_ino)
                    .put("device", stat.st_dev).put("mtime", modified).put("ctime", changed)
                if (Build.VERSION.SDK_INT < 27) {
                    // Android 8.0 的修改时间只精确到秒，另用内容摘要判断同一秒内的写入
                    val digest = MessageDigest.getInstance("SHA-256")
                    val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
                    FileInputStream(fd).use { input ->
                        val buffer = ByteArray(128 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            digest.update(buffer, 0, n)
                        }
                    }
                    state.put("fingerprint", digest.digest().joinToString("") { "%02x".format(it) })
                }
                result.put(name, state)
            }
        }
        return result.toString()
    }

    // ---- 读取期间暂停 checkpoint（见 WalCheckpointPin） ----

    private val pins = ConcurrentHashMap<Int, Pair<String, WalCheckpointPin>>()
    private val nextPin = AtomicInteger(1)
    private val expiry by lazy { Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "qq-pin-expiry").apply { isDaemon = true } } }

    /** 对 [name] 加共享锁并返回句柄；QQ 没在运行或没有 `-shm` 时不需要。句柄 10 分钟后自动释放 */
    fun pin(userId: Int, account: String, name: String): Int = try {
        pinChecked(userId, account, name)
    } catch (e: Exception) {
        // 加不上锁也能读，由应用核对副本是否一致
        PIN_FAILED
    }

    private fun pinChecked(userId: Int, account: String, name: String): Int {
        require(name in databases)
        val shm = source(userId, account, "$name-shm")
        if (!shm.isFile || !qqRunning()) return PIN_NOT_NEEDED
        // 先释放同一文件上次没释放的，同一进程内的 fcntl 锁不能重叠
        pins.entries.filter { it.value.first == shm.path }.forEach { unpin(it.key) }
        val pin = WalCheckpointPin.acquire(shm, PIN_TIMEOUT_MS) ?: return PIN_BUSY
        val handle = nextPin.getAndIncrement()
        pins[handle] = shm.path to pin
        expiry.schedule({ unpin(handle) }, PIN_LIFETIME_MINUTES, TimeUnit.MINUTES)
        return handle
    }

    fun unpin(handle: Int) {
        pins.remove(handle)?.second?.close()
    }

    /** QQ 的主进程或子进程在运行 */
    private fun qqRunning(): Boolean = File("/proc").listFiles()?.any { dir ->
        if (!dir.name.all(Char::isDigit)) return@any false
        val name = runCatching { File(dir, "cmdline").readBytes() }.getOrNull()
            ?.let { String(it).substringBefore('\u0000') } ?: return@any false
        name == QQ_PACKAGE || name.startsWith("$QQ_PACKAGE:")
    } == true

    /** 强制停止 QQ，返回值见 IFileOps.forceStopQq */
    fun forceStop(userId: Int): Int {
        root(userId)
        if (!qqRunning()) return 0
        val process = ProcessBuilder("/system/bin/cmd", "activity", "force-stop", "--user", userId.toString(), QQ_PACKAGE)
            .redirectErrorStream(true)
            .start()
        try {
            // 输出很少，不会写满管道
            if (!process.waitFor(FORCE_STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) process.destroy()
        } finally {
            runCatching { process.inputStream.close() }
            runCatching { process.outputStream.close() }
        }
        // 等进程退出
        repeat(20) {
            if (!qqRunning()) return 1
            Thread.sleep(100)
        }
        return -1
    }

    /** 不需要加锁 */
    const val PIN_NOT_NEEDED = 0

    /** QQ 一直占着锁 */
    const val PIN_BUSY = -1

    /** 出错没加上 */
    const val PIN_FAILED = -2

    private const val QQ_PACKAGE = "com.tencent.mobileqq"
    private const val PIN_TIMEOUT_MS = 10_000L
    private const val PIN_LIFETIME_MINUTES = 10L
    private const val FORCE_STOP_TIMEOUT_SECONDS = 10L

    fun openRead(userId: Int, account: String, name: String): ParcelFileDescriptor {
        require(!name.endsWith("-shm"))
        val file = source(userId, account, name)
        // ErrnoException 不能跨 binder 传递，会让服务进程崩溃，换成能传回去的异常
        val fd = try {
            Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
        } catch (e: ErrnoException) {
            throw IllegalStateException("QQ 数据库文件无法打开：errno=${e.errno}")
        }
        return try {
            require(OsConstants.S_ISREG(Os.fstat(fd).st_mode))
            ParcelFileDescriptor.dup(fd)
        } finally {
            Os.close(fd)
        }
    }
}
