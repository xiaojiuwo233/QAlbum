package com.xjw.qalbum.fileops

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.ErrnoException
import android.system.StructStat
import android.os.Build
import com.xjw.qalbum.qq.QqCacheTargets
import com.xjw.qalbum.service.indexer.MagicBytesDetector
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/**
 * [IFileOps] 的实现，运行在特权进程。
 * 修改时间只精确到秒（以毫秒返回）；精度变了，所有文件都会被当成改过、重新识别一遍
 */
internal object FileOpsImpl {

    /** 还有下一页；其他条目都含 '|'，不会混淆 */
    const val MORE_MARKER = "+"

    /** 目录读不了，后接 errno 与路径 */
    const val DIRECTORY_ERROR_MARKER = "!errno|"

    /** 压缩与还原时同目录临时文件的后缀，扫描会跳过 */
    const val TEMP_SUFFIX = ".qalbum-tmp"

    const val REPLACE_OK = 0
    const val REPLACE_CHANGED = 1
    const val REPLACE_DENIED = 2
    const val REPLACE_IO = 3
    const val REPLACE_MISSING = 4
    const val REPLACE_NO_SPACE = 5

    /** 写不进去时的返回码 */
    fun writeFailure(e: Exception): Int = when ((e as? ErrnoException ?: e.cause as? ErrnoException)?.errno) {
        OsConstants.ENOSPC, OsConstants.EDQUOT -> REPLACE_NO_SPACE
        OsConstants.EACCES, OsConstants.EPERM -> REPLACE_DENIED
        else -> if (e is SecurityException) REPLACE_DENIED else REPLACE_IO
    }

    /** [pathStats] 的状态 */
    const val PATH_PRESENT = 1L
    const val PATH_MISSING = 0L
    const val PATH_DENIED = -1L
    const val PATH_ERROR = -2L

    // ---- 扫描 ----

    /** 列目录、读文件头主要在等存储，所以并行 */
    private val io by lazy { Executors.newFixedThreadPool(IO_THREADS) { Thread(it, "file-ops-io").apply { isDaemon = true } } }
    private const val IO_THREADS = 16

    /** 一个任务处理的文件数 */
    private const val IO_CHUNK = 32

    /** 并行列出 [dirs] 各自的子目录或普通文件，按顺序写进 [out]（见 IFileOps.listDirs） */
    fun listDirs(dirs: Array<String>, directories: Boolean, out: ParcelFileDescriptor) {
        val readable = Array(dirs.size) { fastPath(dirs[it]) }
        val names = readable.map { dir -> io.submit(Callable { File(dir).list() }) }
        val listings = names.mapIndexed { i, listed ->
            listed.get()?.asList()?.chunked(IO_CHUNK)?.map { page -> io.submit(Callable { page.mapNotNull { entry(readable[i], it, directories) } }) }
        }
        writeListings(out, listings.asSequence().mapIndexed { i, pages ->
            try {
                if (pages == null) DirListingCodec.Listing(unreadable(readable[i])) else DirListingCodec.Listing(0, pages.flatMap { it.get() })
            } catch (e: ExecutionException) {
                // 有一项没有权限就算整个目录读不了，免得没列到的图被标成已消失
                DirListingCodec.Listing((e.cause as? ErrnoException)?.errno ?: OsConstants.EIO)
            }
        })
    }

    fun writeListings(out: ParcelFileDescriptor, listings: Sequence<DirListingCodec.Listing>) {
        try {
            DataOutputStream(BufferedOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(out), 64 * 1024)).use { stream ->
                listings.forEach { DirListingCodec.write(stream, it) }
            }
        } catch (_: IOException) {
            // 扫描已停止，另一头不再读
        }
    }

    private fun entry(dir: String, name: String, directories: Boolean): DirListingCodec.Entry? {
        val stat = try {
            Os.lstat("$dir/$name")
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EACCES || e.errno == OsConstants.EPERM) throw e
            return null // 刚被删除
        }
        val wanted = if (directories) OsConstants.S_ISDIR(stat.st_mode) else OsConstants.S_ISREG(stat.st_mode)
        return if (wanted) DirListingCodec.Entry(name, stat.st_size, stat.st_mtime * 1000L) else null
    }

    /** 目录列不出来的错误码，不存在时为 0 */
    private fun unreadable(dir: String): Int = try {
        Os.close(Os.open(dir, OsConstants.O_RDONLY, 0))
        OsConstants.EIO
    } catch (e: ErrnoException) {
        if (e.errno == OsConstants.ENOENT || e.errno == OsConstants.ENOTDIR) 0 else e.errno
    }

    /** 并行认图片，每个文件只打开一次 */
    fun probeImages(paths: Array<String>): IntArray {
        val out = IntArray(paths.size * 3)
        paths.indices.chunked(IO_CHUNK).map { page ->
            io.submit { for (i in page) probe { FileInputStream(fastPath(paths[i])) }.copyInto(out, i * 3) }
        }.forEach { it.get() }
        return out
    }

    /** 格式、宽、高，见 IFileOps.probeImages */
    fun probe(open: () -> FileInputStream): IntArray = try {
        open().use { stream ->
            val file = stream.channel
            // 大多数图片的格式与宽高都在这一块里
            val head = file.readAt(0, HEAD_BYTES)
            val type = MagicBytesDetector.detect(head)
            val size = if (type == null) null else runCatching {
                ImageHeaderParser.parse(file.size()) { offset, length ->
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

    /** 只读打开文件，跨进程直接读取；读不了时为 null */
    fun openRead(path: String): ParcelFileDescriptor? = try {
        ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)
    } catch (_: Exception) {
        null
    }

    /** 本就不存在也算成功 */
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

    /** 按前缀查找文件（见 IFileOps.findFiles），同一目录只读一次 */
    fun findFiles(dirs: Array<String>, prefixes: Array<String>): Array<String> {
        require(dirs.size == prefixes.size)
        val listed = HashMap<String, Array<String>?>()
        val out = ArrayList<String>()
        for (i in dirs.indices) {
            val dir = dirs[i]
            // 状态按原路径取，与之后移动、删除时的核对一致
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
     * 让其他应用目录里的文件能改名移进回收站目录 [dir]，仅 Root。
     * 目录带「继承配额」标记时，配额不同的文件改名进来会被拒绝（EXDEV）；去掉标记后可以改名，送回时也一样
     */
    fun allowRenameInto(dir: String): Int {
        if (Os.getuid() != 0) return 0
        val lower = lowerPath(dir) ?: return 0
        if (!lower.contains("/Android/data/") || !lower.endsWith("/quarantine") || lower.split('/').any { it == ".." }) return 0
        return try {
            // 目录由应用自己创建，这里不新建
            if (!File(lower).isDirectory) return -1
            val process = ProcessBuilder("/system/bin/chattr", "-P", lower).redirectErrorStream(true).start()
            process.inputStream.use { it.readBytes() }
            if (process.waitFor() == 0) 1 else -1
        } catch (_: Exception) {
            -1
        }
    }

    /** 只读时用的路径：Root 直接读底层位置，不经 FUSE 快得多。先按 inode 确认是同一个目录，否则用原路径 */
    private fun fastPath(path: String): String {
        if (Os.getuid() != 0) return path
        val lower = lowerPath(path) ?: return path
        val top = path.split('/', limit = 8).takeIf { it.size == 8 }?.dropLast(1)?.joinToString("/") ?: return path
        val same = sameStorage.getOrPut(top) { runCatching { Os.lstat(top).st_ino == Os.lstat(lowerPath(top)!!).st_ino }.getOrDefault(false) }
        return if (same) lower else path
    }

    private val sameStorage = ConcurrentHashMap<String, Boolean>()

    /** /storage/emulated/<用户>/… 在底层是 /data/media/<用户>/… */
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
                // 先独占创建空文件占位，不会覆盖已有的文件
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

    /** 恢复时原来的目录可能已经不在，按上一级的属主与权限补建 */
    private fun ensureParent(path: String) {
        val bucket = File(path).parentFile ?: return
        for (dir in listOfNotNull(bucket.parentFile, bucket)) {
            // 其他线程刚建好的直接用
            if (dir.exists() || !dir.mkdir()) continue
            val parent = Os.lstat(dir.parent ?: return)
            try {
                Os.chown(dir.path, parent.st_uid, parent.st_gid)
                Os.chmod(dir.path, parent.st_mode and 0xFFF)
            } catch (_: ErrnoException) {
                // shell 改不了属主，放开读写，否则 QQ 进不去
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

    private fun FileChannel.readAt(offset: Long, length: Int): ByteArray {
        if (offset < 0 || offset >= size()) return ByteArray(0)
        val buf = ByteBuffer.allocate(minOf(length.toLong(), size() - offset).toInt())
        while (buf.hasRemaining()) if (read(buf, offset + buf.position()) < 0) break
        return if (buf.hasRemaining()) buf.array().copyOf(buf.position()) else buf.array()
    }

    /** 替换原图（见 IFileOps.replaceFileChecked）：备份用复制，新内容先写成临时文件，最后改名覆盖，原路径始终有文件 */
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
        } catch (e: Exception) {
            temp.delete()
            if (backupCreated) File(backup).delete()
            return writeFailure(e)
        }
    }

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
        } catch (e: Exception) {
            temp.delete()
            return writeFailure(e)
        }
    }

    /** 从回收站送回（见 IFileOps.writeFileChecked），不覆盖已有的文件 */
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
        } catch (e: Exception) {
            temp.delete()
            return writeFailure(e)
        }
    }

    /** 新文件的属主与权限参照谁：原文件的属主与目录一致时按原文件，否则按所在目录 */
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
     * 把 [path] 的属主与权限设成与 [reference] 一致，否则 QQ 读不到。shell 改不了属主，就放开读写；
     * 其他应用进不了 QQ 的目录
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

    /** 复制 [from] 并落盘，[to] 已存在时失败 */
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

    /** [statFiles] 的一项里精确到微秒的修改时间，Android 8.0 上没有 */
    fun preciseMtime(state: String): Long? = state.split('|').getOrNull(3)?.split(':')?.takeIf { it.size == 7 }
        ?.let { it[3].toLong() * 1_000_000 + it[4].toLong() / 1_000 }

    /** 拒绝修改 QQ 的数据库。按解析符号链接后的真实路径判断，父目录的结果缓存下来 */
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

    /** 清空 QQ 的缓存目录（见 IFileOps.clearQqCache），按真实路径核对，不跟随符号链接 */
    fun clearQqCache(paths: Array<String>): LongArray {
        val out = LongArray(paths.size * 3)
        paths.forEachIndexed { i, path ->
            val target = QqCacheTargets.clearablePath(path)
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

    internal class Tree(val state: Long = PATH_PRESENT, var files: Long = 0, var bytes: Long = 0, var failed: Long = 0)

    private fun stateOf(errno: Int): Long = when (errno) {
        OsConstants.ENOENT, OsConstants.ENOTDIR -> PATH_MISSING
        OsConstants.EACCES, OsConstants.EPERM -> PATH_DENIED
        else -> PATH_ERROR
    }

    /** 递归统计 [path]，不跟随符号链接，读不了的子目录跳过 */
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

    /** 删掉 [path] 里的全部内容，先删文件再删空目录 */
    internal fun clearContents(path: String): Tree {
        val stat = try {
            Os.lstat(path)
        } catch (e: ErrnoException) {
            return if (stateOf(e.errno) == PATH_MISSING) Tree() else Tree(failed = 1)
        }
        if (!OsConstants.S_ISDIR(stat.st_mode)) {
            return if (File(path).delete()) Tree(files = 1, bytes = stat.st_size) else Tree(failed = 1)
        }
        val result = Tree()
        // 倒过来删就是先子目录后父目录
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

    /** 递归列出 [root] 下的普通文件（见 IFileOps.walkFiles），连续翻页用同一份快照 */
    fun walkFiles(root: String, offset: Int, limit: Int, collect: (String) -> Array<String> = { collectFiles(fastPath(it)) }): Array<String> {
        val cached = walkSnapshot
        val snap = if (offset > 0 && cached != null && cached.root == root) cached else {
            WalkSnapshot(root, collect(root)).also { walkSnapshot = it }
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

        /** 读不了时为 null */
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
        // 逐层往下，同一层的目录并行读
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

    const val MAX_WALK_DEPTH = 12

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
