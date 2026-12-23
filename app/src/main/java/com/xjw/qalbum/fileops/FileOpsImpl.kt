package com.xjw.qalbum.fileops

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.ErrnoException
import android.system.StructStat
import android.os.Build
import com.xjw.qalbum.service.indexer.MagicBytesDetector
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/**
 * [IFileOps] 的真正实现，运行在特权进程内（Root 进程或 Shizuku 的 shell 进程）。
 *
 * mtime 统一截断到整秒（×1000 返回毫秒），与已入库的数据同一精度：精度变了，所有文件都会被当成改过、重新识别一遍。
 */
internal object FileOpsImpl {

    /** 「还有下一页」哨兵。真实条目都含 '|'，不会冲突。 */
    const val MORE_MARKER = "+"

    /** 目录枚举错误，后接 errno|path；与正常条目及翻页哨兵不冲突。 */
    const val DIRECTORY_ERROR_MARKER = "!errno|"

    /** 压缩 / 还原原图时在同目录写的临时文件后缀（扫描跳过这类文件，见 ScanPipeline） */
    const val TEMP_SUFFIX = ".qalbum-tmp"

    const val REPLACE_OK = 0
    const val REPLACE_CHANGED = 1
    const val REPLACE_DENIED = 2
    const val REPLACE_IO = 3
    const val REPLACE_MISSING = 4

    /** [pathStats] 的状态 */
    const val PATH_PRESENT = 1L
    const val PATH_MISSING = 0L
    const val PATH_DENIED = -1L
    const val PATH_ERROR = -2L

    // ---- 扫描 ----

    /** 列目录、读文件头都在等存储：几个线程同时进行 */
    private val io by lazy { Executors.newFixedThreadPool(IO_THREADS) { Thread(it, "file-ops-io").apply { isDaemon = true } } }
    private const val IO_THREADS = 16

    /** 一个任务处理这么多个文件 */
    private const val IO_CHUNK = 32

    /** 并行列出 [dirs] 各自的子目录或普通文件，按顺序写进 [out]（见 IFileOps.listDirs） */
    fun listDirs(dirs: Array<String>, directories: Boolean, out: ParcelFileDescriptor) {
        val readable = Array(dirs.size) { fastPath(dirs[it]) }
        val names = readable.map { dir -> io.submit(Callable { File(dir).list() }) }
        val listings = names.mapIndexed { i, listed ->
            listed.get()?.asList()?.chunked(IO_CHUNK)?.map { page -> io.submit(Callable { page.mapNotNull { entry(readable[i], it, directories) } }) }
        }
        try {
            DataOutputStream(BufferedOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(out), 64 * 1024)).use { stream ->
                listings.forEachIndexed { i, pages ->
                    val listing = try {
                        if (pages == null) DirListingCodec.Listing(unreadable(readable[i])) else DirListingCodec.Listing(0, pages.flatMap { it.get() })
                    } catch (e: ExecutionException) {
                        // 有一项没有权限读：整个目录算读不了，免得没列到的图被标成已消失
                        DirListingCodec.Listing((e.cause as? ErrnoException)?.errno ?: OsConstants.EIO)
                    }
                    DirListingCodec.write(stream, listing)
                }
            }
        } catch (_: IOException) {
            // 扫描停了，管道那头不再读
        }
    }

    private fun entry(dir: String, name: String, directories: Boolean): DirListingCodec.Entry? {
        val stat = try {
            Os.lstat("$dir/$name")
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EACCES || e.errno == OsConstants.EPERM) throw e
            return null // 刚被删掉
        }
        val wanted = if (directories) OsConstants.S_ISDIR(stat.st_mode) else OsConstants.S_ISREG(stat.st_mode)
        return if (wanted) DirListingCodec.Entry(name, stat.st_size, stat.st_mtime * 1000L) else null
    }

    /** 目录列不出来的原因；本来就没有这个目录为 0 */
    private fun unreadable(dir: String): Int = try {
        Os.close(Os.open(dir, OsConstants.O_RDONLY, 0))
        OsConstants.EIO
    } catch (e: ErrnoException) {
        if (e.errno == OsConstants.ENOENT || e.errno == OsConstants.ENOTDIR) 0 else e.errno
    }

    /** 并行认图片（见 IFileOps.probeImages）：每个文件只打开一次，格式与宽高一起读出来 */
    fun probeImages(paths: Array<String>): IntArray {
        val out = IntArray(paths.size * 3)
        paths.indices.chunked(IO_CHUNK).map { page ->
            io.submit { for (i in page) probe(fastPath(paths[i])).copyInto(out, i * 3) }
        }.forEach { it.get() }
        return out
    }

    private fun probe(path: String): IntArray = try {
        RandomAccessFile(path, "r").use { file ->
            // 大多数图的格式和宽高都在开头这一块里，不必一小段一小段地读
            val head = file.readAt(0, HEAD_BYTES)
            val type = MagicBytesDetector.detect(head)
            val size = if (type == null) null else runCatching {
                ImageHeaderParser.parse(file.length()) { offset, length ->
                    if (offset + length <= head.size) head.copyOfRange(offset.toInt(), offset.toInt() + length) else file.readAt(offset, length)
                }
            }.getOrNull()
            intArrayOf(if (head.isEmpty()) PROBE_UNREADABLE else type?.ordinal ?: PROBE_NOT_IMAGE, size?.width ?: 0, size?.height ?: 0)
        }
    } catch (_: Exception) {
        intArrayOf(PROBE_UNREADABLE, 0, 0)
    }

    private const val HEAD_BYTES = 4096
    const val PROBE_NOT_IMAGE = -1
    const val PROBE_UNREADABLE = -2

    fun readHeaders(paths: Array<String>, n: Int): ByteArray {
        val headers = ArrayList<ByteArray?>(paths.size)
        val buf = ByteArray(n)
        for (path in paths) {
            headers.add(readHeader(path, n, buf))
        }
        return HeaderBatchCodec.pack(headers)
    }

    /**
     * 只读打开文件并返回 [ParcelFileDescriptor]：客户端拿到的 fd 指向特权进程已
     * 打开的文件（权限在 open 时校验），可跨进程直读、不走文本管道、不派生进程。
     * 不可读 / 不存在返回 null（客户端按损坏处理）。
     */
    fun openRead(path: String): ParcelFileDescriptor? = try {
        ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)
    } catch (_: Exception) {
        null
    }

    /**
     * 批量删除：进程内原生 unlink，每个路径一个布尔结果（顺序对应）。
     * 「本就不存在」按成功处理——与历史 shell `rm -f` 的语义一致（缺失文件返回 0）。
     */
    fun deleteFiles(paths: Array<String>): BooleanArray {
        val res = BooleanArray(paths.size)
        for (i in paths.indices) {
            res[i] = try {
                val f = File(paths[i])
                !f.exists() || f.delete()
            } catch (_: Exception) {
                false
            }
        }
        return res
    }

    fun statFiles(paths: Array<String>): Array<String> = paths.map(::statLine).toTypedArray()

    private fun statLine(path: String): String = try {
        val stat = Os.lstat(path)
        if (!OsConstants.S_ISREG(stat.st_mode)) "O"
        else "S|${stat.st_size}|${stat.st_mtime * 1000L}|${stamp(stat)}"
    } catch (e: ErrnoException) { if (e.errno == OsConstants.ENOENT) "M" else "E" }
    catch (_: Exception) { "E" }

    /**
     * 删除规划用（见 IFileOps.findFiles）：每个 (目录, 前缀) 列出目录里以前缀开头的文件及状态，每项 "i|名字|状态"
     * （状态同 [statFiles]）。同一目录只读一次；目录读不出时一项 "i||M"（不存在）或 "i||E"。
     * 比逐个核对同一张图的几十个可能的文件名（版本 × 别名后缀，几乎都不存在）少得多。
     */
    fun findFiles(dirs: Array<String>, prefixes: Array<String>): Array<String> {
        require(dirs.size == prefixes.size)
        val listed = HashMap<String, Array<String>?>()
        val out = ArrayList<String>()
        for (i in dirs.indices) {
            val dir = dirs[i]
            // 名字从底层目录读，状态仍按原路径取，与之后移动 / 删除时的核对一致
            val names = if (dir in listed) listed[dir] else (File(fastPath(dir)).list() ?: File(dir).list()).also { listed[dir] = it }
            if (names == null) {
                out += "$i||" + if (statLine(dir) == "M") "M" else "E"
                continue
            }
            for (name in names) if (name.startsWith(prefixes[i])) out += "$i|$name|" + statLine("$dir/$name")
        }
        return out.toTypedArray()
    }

    /**
     * 让别的应用目录里的文件能改名移进回收站目录 [dir]（仅 Root，见 IFileOps.allowRenameInto）。
     * Android 给每个应用的外部目录分了存储配额（project ID），目录带「继承配额」标记时，配额不同的文件改名进来
     * 会被拒（EXDEV），只能逐个复制。去掉回收站目录的这个标记后改名照常：文件保留原来的配额，送回时也能改名回去。
     * 返回 1 已处理、0 不支持（不是 Root / 不是应用外部目录里的回收站）、-1 失败。
     */
    fun allowRenameInto(dir: String): Int {
        if (Os.getuid() != 0) return 0
        val lower = lowerPath(dir) ?: return 0
        if (!lower.contains("/Android/data/") || !lower.endsWith("/quarantine") || lower.split('/').any { it == ".." }) return 0
        return try {
            // 回收站目录由 App 自己建（属主是 App），这里不新建
            if (!File(lower).isDirectory) return -1
            val process = ProcessBuilder("/system/bin/chattr", "-P", lower).redirectErrorStream(true).start()
            process.inputStream.use { it.readBytes() }
            if (process.waitFor() == 0) 1 else -1
        } catch (_: Exception) {
            -1
        }
    }

    /**
     * 只读时用的路径：Root 直接读外部存储的底层位置，不经 FUSE 快一二十倍；其余身份进不去，用原路径。
     * 底层是不是同一个目录按应用的外部目录核对一次 inode（两边只有设备号不同），对不上也用原路径。
     */
    private fun fastPath(path: String): String {
        if (Os.getuid() != 0) return path
        val lower = lowerPath(path) ?: return path
        val top = path.split('/', limit = 8).takeIf { it.size == 8 }?.dropLast(1)?.joinToString("/") ?: return path
        val same = sameStorage.getOrPut(top) { runCatching { Os.lstat(top).st_ino == Os.lstat(lowerPath(top)!!).st_ino }.getOrDefault(false) }
        return if (same) lower else path
    }

    private val sameStorage = ConcurrentHashMap<String, Boolean>()

    /** 外部存储在底层文件系统上的位置：/storage/emulated/<用户>/… = /data/media/<用户>/…（属性只能在底层改，读目录也快） */
    private fun lowerPath(path: String): String? =
        LOWER_STORAGE.matchEntire(path)?.let { "/data/media/${it.groupValues[1]}${it.groupValues[2]}" }

    private val LOWER_STORAGE = Regex("^/storage/emulated/(\\d+)(/.*)$")

    fun moveFilesChecked(sources: Array<String>, targets: Array<String>, stamps: Array<String>): BooleanArray {
        require(sources.size == targets.size && sources.size == stamps.size)
        val guard = MutationGuard()
        return BooleanArray(sources.size) { i ->
            var reserved: StructStat? = null
            try {
                check(guard.allowed(sources[i]) && guard.allowed(targets[i]))
                check(matches(sources[i], stamps[i]))
                // 独占创建自己的空占位：不会覆盖既有隔离文件，也不依赖先 exists 再 rename 的竞态窗口。
                val fd = createExclusive(targets[i])
                try { reserved = Os.fstat(fd) } finally { Os.close(fd) }
                check(matches(sources[i], stamps[i]))
                Os.rename(sources[i], targets[i])
                reserved = null
                true
            } catch (_: Exception) { false }
            finally {
                reserved?.let { own ->
                    runCatching { val actual = Os.lstat(targets[i]); if (actual.st_ino == own.st_ino && actual.st_dev == own.st_dev) File(targets[i]).delete() }
                }
            }
        }
    }

    private fun createExclusive(path: String): FileDescriptor {
        val flags = OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY
        return try {
            Os.open(path, flags, 0x180)
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.ENOENT) throw e
            ensureParent(path)
            Os.open(path, flags, 0x180)
        }
    }

    /** 恢复时原来的分桶目录可能已经不在（重装过 QQ、清理工具删了空目录）：补建，属主与权限跟上一级一致 */
    private fun ensureParent(path: String) {
        val bucket = File(path).parentFile ?: return
        for (dir in listOfNotNull(bucket.parentFile, bucket)) {
            // 几个文件同时恢复：别的线程刚建好的直接用
            if (dir.exists() || !dir.mkdir()) continue
            val parent = Os.lstat(dir.parent ?: return)
            try {
                Os.chown(dir.path, parent.st_uid, parent.st_gid)
                Os.chmod(dir.path, parent.st_mode and 0xFFF)
            } catch (_: ErrnoException) {
                // shell 改不了属主：放开读写，否则 QQ 进不去（见 matchOwnership）
                Os.chmod(dir.path, 0x1FF)
            }
        }
    }

    fun deleteFilesChecked(paths: Array<String>, stamps: Array<String>): BooleanArray {
        require(paths.size == stamps.size)
        val guard = MutationGuard()
        return BooleanArray(paths.size) { i ->
            try {
                check(guard.allowed(paths[i]) && matches(paths[i], stamps[i]))
                check(File(paths[i]).delete())
                true
            } catch (_: Exception) { false }
        }
    }

    private fun RandomAccessFile.readAt(offset: Long, length: Int): ByteArray {
        if (offset < 0 || offset >= length()) return ByteArray(0)
        seek(offset)
        val buf = ByteArray(minOf(length.toLong(), length() - offset).toInt())
        var total = 0
        while (total < buf.size) {
            val r = read(buf, total, buf.size - total)
            if (r < 0) break
            total += r
        }
        return if (total == buf.size) buf else buf.copyOf(total)
    }

    /**
     * 原图压缩的替换（见 IFileOps.replaceFileChecked）。全程不留下「原路径没有文件」的窗口：
     * 备份是复制出来的，新内容先落成同目录临时文件，最后一步原子改名覆盖原图。
     * 临时文件由本进程（root / shell）新建，改名前先换成原文件的属主与权限（见 [matchOwnership]），否则 QQ 读不到自己的缓存。
     */
    fun replaceFileChecked(target: String, content: ParcelFileDescriptor, backup: String, stamp: String, mtimeMs: Long): Int {
        val guard = MutationGuard()
        val temp = File("$target$TEMP_SUFFIX")
        var backupCreated = false
        try {
            if (!guard.allowed(target) || (backup.isNotEmpty() && !guard.allowed(backup))) return REPLACE_DENIED
            if (!matches(target, stamp)) return REPLACE_CHANGED
            if (backup.isNotEmpty()) {
                copyExclusive(File(target), File(backup))
                backupCreated = true
            }
            temp.delete()
            ParcelFileDescriptor.AutoCloseInputStream(content).use { input ->
                FileOutputStream(temp).use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            matchOwnership(temp.path, ownerReference(target))
            temp.setLastModified(mtimeMs)
            if (!matches(target, stamp)) {
                temp.delete()
                if (backupCreated) File(backup).delete()
                return REPLACE_CHANGED
            }
            Os.rename(temp.path, target)
            return REPLACE_OK
        } catch (_: Exception) {
            temp.delete()
            if (backupCreated) File(backup).delete()
            return REPLACE_IO
        }
    }

    /** 还原原图（见 IFileOps.restoreFileChecked） */
    fun restoreFileChecked(backup: String, target: String, stamp: String, mtimeMs: Long): Int {
        val guard = MutationGuard()
        val temp = File("$target$TEMP_SUFFIX")
        try {
            if (!guard.allowed(target) || !guard.allowed(backup)) return REPLACE_DENIED
            if (!File(backup).isFile) return REPLACE_MISSING
            val targetOk = if (stamp.isEmpty()) !File(target).exists() else matches(target, stamp)
            if (!targetOk) return REPLACE_CHANGED
            ensureParent(target)
            temp.delete()
            FileInputStream(backup).use { input ->
                FileOutputStream(temp).use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            matchOwnership(temp.path, ownerReference(target))
            temp.setLastModified(mtimeMs)
            val stillOk = if (stamp.isEmpty()) !File(target).exists() else matches(target, stamp)
            if (!stillOk) {
                temp.delete()
                return REPLACE_CHANGED
            }
            Os.rename(temp.path, target)
            File(backup).delete()
            return REPLACE_OK
        } catch (_: Exception) {
            temp.delete()
            return REPLACE_IO
        }
    }

    /** 从回收站送回（见 IFileOps.writeFileChecked）：不覆盖已有文件，新文件的属主与权限跟所在目录一致 */
    fun writeFileChecked(target: String, content: ParcelFileDescriptor, mtimeMs: Long): Int {
        val guard = MutationGuard()
        val temp = File("$target$TEMP_SUFFIX")
        try {
            if (!guard.allowed(target)) return REPLACE_DENIED
            if (File(target).exists()) return REPLACE_CHANGED
            ensureParent(target)
            temp.delete()
            ParcelFileDescriptor.AutoCloseInputStream(content).use { input ->
                FileOutputStream(temp).use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            matchOwnership(temp.path, ownerReference(target))
            temp.setLastModified(mtimeMs)
            if (File(target).exists()) {
                temp.delete()
                return REPLACE_CHANGED
            }
            Os.rename(temp.path, target)
            return REPLACE_OK
        } catch (_: Exception) {
            temp.delete()
            return REPLACE_IO
        }
    }

    /**
     * 新文件该跟谁一致：原文件属于所在目录的属主时照抄原文件（连同权限）；没有原文件、或原文件本身属主就不对
     * （Shizuku 改不了属主时留下的）时按所在目录（QQ 的目录属于 QQ）。
     */
    private fun ownerReference(target: String): StructStat {
        val dir = Os.lstat(File(target).parent ?: "/")
        val file = try {
            Os.lstat(target)
        } catch (_: ErrnoException) {
            return dir
        }
        return if (file.st_uid == dir.st_uid) file else dir
    }

    /**
     * 让本进程新建的 [path] 与 [reference] 同属主、同组、同权限：QQ 的缓存文件属于 QQ（组 ext_data_rw，权限 660），
     * root / shell 新建的文件 QQ 读不到。root 直接改属主；shell（Shizuku）改不了属主，就放开读写权限 ——
     * 文件所在的 QQ 目录只有 QQ 和系统能进，别的应用仍然碰不到它。
     */
    private fun matchOwnership(path: String, reference: StructStat) {
        val owned = try {
            Os.chown(path, reference.st_uid, reference.st_gid)
            true
        } catch (_: ErrnoException) {
            false
        }
        val mode = if (OsConstants.S_ISDIR(reference.st_mode)) 0x1B0 else reference.st_mode and 0x1FF
        Os.chmod(path, if (owned) mode else 0x1B6)
    }

    /** 独占创建 [to]（已存在则失败，不覆盖）后整份复制 [from] 并落盘 */
    private fun copyExclusive(from: File, to: File) {
        to.parentFile?.mkdirs()
        if (!to.createNewFile()) throw IOException("${to.path} 已存在")
        try {
            FileOutputStream(to).use { output ->
                FileInputStream(from).use { input -> input.copyTo(output) }
                output.fd.sync()
            }
        } catch (e: Exception) {
            to.delete()
            throw e
        }
    }

    private fun matches(path: String, expected: String): Boolean {
        val stat = Os.lstat(path)
        return OsConstants.S_ISREG(stat.st_mode) && stamp(stat) == expected
    }

    private fun stamp(stat: StructStat): String {
        val modified = if (Build.VERSION.SDK_INT >= 27) "${stat.st_mtim.tv_sec}:${stat.st_mtim.tv_nsec}" else stat.st_mtime.toString()
        val changed = if (Build.VERSION.SDK_INT >= 27) "${stat.st_ctim.tv_sec}:${stat.st_ctim.tv_nsec}" else stat.st_ctime.toString()
        return "${stat.st_dev}:${stat.st_ino}:${stat.st_size}:$modified:$changed"
    }

    /**
     * 关联清理只能操作图片缓存；即使调用方意外传入 QQ 数据库，也拒绝修改。
     * 按父目录解析真实路径（目录级符号链接照样识别）：同一批文件只分布在少数几个目录里，逐个 canonicalPath
     * 要对每一级路径各 stat 一次，是批量移动里最慢的一步，这里按目录缓存。最后一级是符号链接的，
     * 移动 / 删除前的 lstat 核验（必须是普通文件）与独占创建都会拒绝它。
     */
    private class MutationGuard {
        private val dirs = HashMap<String, String>()

        fun allowed(path: String): Boolean {
            if (!path.startsWith('/') || path.split('/').any { it == ".." }) return false
            val slash = path.lastIndexOf('/')
            val parent = if (slash > 0) path.substring(0, slash) else "/"
            val resolved = dirs.getOrPut(parent) { File(parent).canonicalPath }.trimEnd('/') + "/" + path.substring(slash + 1)
            return !QQ_DATABASES.containsMatchIn(resolved)
        }
    }

    private val QQ_DATABASES = Regex("/data/(?:user/\\d+|user_de/\\d+|data)/com\\.tencent\\.mobileqq/databases(?:/|$)")

    // ---- QQ 缓存页 ----

    /** 每个路径 [状态, 文件数, 字节数]（见 IFileOps.pathStats） */
    fun pathStats(paths: Array<String>): LongArray {
        val out = LongArray(paths.size * 3)
        paths.map { io.submit(Callable { measure(fastPath(it)) }) }.forEachIndexed { i, measured ->
            val tree = measured.get()
            out[i * 3] = tree.state
            out[i * 3 + 1] = tree.files
            out[i * 3 + 2] = tree.bytes
        }
        return out
    }

    /** [dir] 下占用最大的 [limit] 项（见 IFileOps.largestChildren） */
    fun largestChildren(dir: String, limit: Int): Array<String> {
        val base = fastPath(dir)
        val names = File(base).list() ?: return emptyArray()
        class Child(val kind: Char, val tree: Tree, val name: String)
        return names.mapNotNull { name ->
            val child = "$base/$name"
            val stat = try {
                Os.lstat(child)
            } catch (_: ErrnoException) {
                return@mapNotNull null
            }
            if (OsConstants.S_ISDIR(stat.st_mode)) Child('D', measure(child), name) else Child('F', Tree(PATH_PRESENT, 1, stat.st_size), name)
        }
            .sortedByDescending { it.tree.bytes }
            .take(limit)
            .map { "${it.kind}|${it.tree.files}|${it.tree.bytes}|${it.name}" }
            .toTypedArray()
    }

    /**
     * 清空 QQ 的缓存目录（见 IFileOps.clearQqCache）：与 QQ 自己的 FileUtils.deleteFilesInDirectory 一样删掉里面的全部内容、
     * 保留目录本身。只接受 [com.xjw.qalbum.qq.QqCacheTargets] 登记的目录（按真实路径核对）；遍历不跟随符号链接，链接本身照删。
     */
    fun clearQqCache(paths: Array<String>): LongArray {
        val out = LongArray(paths.size * 3)
        paths.forEachIndexed { i, path ->
            val target = com.xjw.qalbum.qq.QqCacheTargets.clearablePath(path)
            if (target == null) {
                out[i * 3] = -1
                return@forEachIndexed
            }
            val result = clearContents(target)
            out[i * 3] = result.files
            out[i * 3 + 1] = result.bytes
            out[i * 3 + 2] = result.failed
        }
        return out
    }

    /** 清空 [path] 里的内容、不核对是不是 QQ 登记的目录（[clearQqCache] 核对过再调；测试直接用）：[删掉的文件数, 字节数, 没删掉的项数] */
    internal fun clearContentsUnchecked(path: String): LongArray = clearContents(path).let { longArrayOf(it.files, it.bytes, it.failed) }

    private class Tree(val state: Long = PATH_PRESENT, var files: Long = 0, var bytes: Long = 0, var failed: Long = 0)

    private fun stateOf(errno: Int): Long = when (errno) {
        OsConstants.ENOENT, OsConstants.ENOTDIR -> PATH_MISSING
        OsConstants.EACCES, OsConstants.EPERM -> PATH_DENIED
        else -> PATH_ERROR
    }

    /** 递归统计 [path]：不跟随符号链接，读不了的子目录跳过 */
    private fun measure(path: String): Tree {
        val stat = try {
            Os.lstat(path)
        } catch (e: ErrnoException) {
            return Tree(stateOf(e.errno))
        }
        if (!OsConstants.S_ISDIR(stat.st_mode)) return Tree(PATH_PRESENT, 1, stat.st_size)
        if (File(path).list() == null) return Tree(PATH_DENIED)
        val tree = Tree()
        val pending = ArrayDeque<String>()
        pending.add(path)
        while (pending.isNotEmpty()) {
            val dir = pending.removeLast()
            val names = File(dir).list() ?: continue
            for (name in names) {
                val child = "$dir/$name"
                val st = try {
                    Os.lstat(child)
                } catch (_: ErrnoException) {
                    continue
                }
                if (OsConstants.S_ISDIR(st.st_mode)) {
                    pending.add(child)
                } else {
                    tree.files++
                    tree.bytes += st.st_size
                }
            }
        }
        return tree
    }

    /** 删掉 [path] 里的全部内容（[path] 是文件时删掉它）：先删文件，再从最深处删空目录 */
    private fun clearContents(path: String): Tree {
        val stat = try {
            Os.lstat(path)
        } catch (e: ErrnoException) {
            return if (stateOf(e.errno) == PATH_MISSING) Tree() else Tree(failed = 1)
        }
        if (!OsConstants.S_ISDIR(stat.st_mode)) {
            return if (File(path).delete()) Tree(files = 1, bytes = stat.st_size) else Tree(failed = 1)
        }
        val result = Tree()
        // 先序发现的子目录：倒过来删就是先删子目录、再删父目录
        val dirs = ArrayList<String>()
        val pending = ArrayDeque<String>()
        pending.add(path)
        while (pending.isNotEmpty()) {
            val dir = pending.removeLast()
            val names = File(dir).list()
            if (names == null) {
                result.failed++
                continue
            }
            for (name in names) {
                val child = "$dir/$name"
                val st = try {
                    Os.lstat(child)
                } catch (e: ErrnoException) {
                    if (stateOf(e.errno) != PATH_MISSING) result.failed++
                    continue
                }
                if (OsConstants.S_ISDIR(st.st_mode)) {
                    dirs += child
                    pending.add(child)
                } else if (File(child).delete()) {
                    result.files++
                    result.bytes += st.st_size
                } else {
                    result.failed++
                }
            }
        }
        for (dir in dirs.asReversed()) {
            if (!File(dir).delete()) result.failed++
        }
        return result
    }

    // ---- 视频页 ----

    private class WalkSnapshot(val root: String, val entries: Array<String>)

    @Volatile
    private var walkSnapshot: WalkSnapshot? = null

    /** 递归列出 [root] 下的普通文件（见 IFileOps.walkFiles）；同一 root 从 offset 0 起的连续翻页基于同一份快照 */
    fun walkFiles(root: String, offset: Int, limit: Int): Array<String> {
        val cached = walkSnapshot
        val snap = if (offset > 0 && cached != null && cached.root == root) cached else {
            WalkSnapshot(root, collectFiles(fastPath(root))).also { walkSnapshot = it }
        }
        val entries = snap.entries
        if (offset >= entries.size) {
            if (walkSnapshot === snap) walkSnapshot = null
            return emptyArray()
        }
        val end = minOf(offset + limit, entries.size)
        val out = ArrayList<String>(end - offset + 1)
        for (i in offset until end) out += entries[i]
        if (end < entries.size) out += MORE_MARKER else if (walkSnapshot === snap) walkSnapshot = null
        return out.toTypedArray()
    }

    private fun collectFiles(root: String): Array<String> {
        class Listed(val dirs: List<String>, val files: List<Pair<String, String>>)

        /** 一个目录里的子目录与文件；读不了为 null */
        fun list(relative: String): Listed? {
            val dir = if (relative.isEmpty()) root else "$root/$relative"
            val names = File(dir).list() ?: return if (statLine(dir) == "M") Listed(emptyList(), emptyList()) else null
            val dirs = ArrayList<String>()
            val files = ArrayList<Pair<String, String>>()
            for (name in names) {
                if (name.startsWith('.')) continue
                val child = if (relative.isEmpty()) name else "$relative/$name"
                val st = try {
                    Os.lstat("$root/$child")
                } catch (_: ErrnoException) {
                    continue
                }
                when {
                    OsConstants.S_ISDIR(st.st_mode) -> dirs += child
                    OsConstants.S_ISREG(st.st_mode) -> files += child to "${st.st_size}|${st.st_mtime * 1000L}|$child"
                }
            }
            return Listed(dirs, files)
        }

        val found = ArrayList<Pair<String, String>>()
        var unreadable = false
        var level = listOf("")
        // 一层一层往下，同一层的目录并行读
        repeat(MAX_WALK_DEPTH + 1) {
            val listed = level.map { dir -> io.submit(Callable { list(dir) }) }.map { it.get() }
            if (null in listed) unreadable = true
            listed.forEach { it?.files?.let(found::addAll) }
            level = listed.flatMap { it?.dirs.orEmpty() }
        }
        found.sortBy { it.first }
        val entries = found.map { it.second }
        return (if (unreadable) listOf("$DIRECTORY_ERROR_MARKER|$root") + entries else entries).toTypedArray()
    }

    private const val MAX_WALK_DEPTH = 12

    private fun readHeader(path: String, n: Int, buf: ByteArray): ByteArray? = try {
        FileInputStream(path).use { stream ->
            var total = 0
            while (total < n) {
                val r = stream.read(buf, total, n - total)
                if (r == -1) break
                total += r
            }
            if (total == 0) null else buf.copyOf(total)
        }
    } catch (_: Exception) {
        null
    }
}
