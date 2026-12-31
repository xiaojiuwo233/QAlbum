package com.xjw.qalbum.fileops

import android.os.ParcelFileDescriptor
import android.system.OsConstants
import com.xjw.qalbum.qq.QqCacheTargets
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * 直接访问在 Android 11 起的文件操作，在应用进程里执行。授权的目录经 [tree] 读写，应用自己的文件照常按路径读写。
 * 文档接口设不了修改时间，写回的文件时间是写的时候（见 isSameFile）；也不能改名覆盖，替换时先删旧文件再改名
 */
internal class DocumentFileOps(
    private val tree: DocumentTree,
    /** 操作名与异常，供统计 */
    private val onFailure: (operation: String, error: Exception) -> Unit = { _, _ -> },
) : FileOpsBinder() {

    private val io by lazy { Executors.newFixedThreadPool(THREADS) { Thread(it, "document-io").apply { isDaemon = true } } }

    private fun <T> parallel(count: Int, work: (Int) -> T): List<T> =
        if (count == 1) listOf(work(0)) else List(count) { i -> io.submit(Callable { work(i) }) }.map { it.get() }

    // ---- 读 ----

    override fun listDirs(dirs: Array<String>, directories: Boolean, output: ParcelFileDescriptor) {
        val listings = parallel(dirs.size) { i ->
            var errno = OsConstants.EACCES
            list(dirs[i]) { if (it !is SecurityException) errno = OsConstants.EIO }?.let { entries ->
                DirListingCodec.Listing(0, entries.filter { it.directory == directories }.map { DirListingCodec.Entry(it.name, it.size, it.mtimeMs) })
            } ?: DirListingCodec.Listing(errno)
        }
        FileOpsImpl.writeListings(output, listings.asSequence())
    }

    override fun probeImages(paths: Array<String>): IntArray = parallel(paths.size) { i -> FileOpsImpl.probe { stream(paths[i]) } }
        .flatMap { it.asList() }.toIntArray()

    override fun readHeaders(paths: Array<String>, n: Int): ByteArray =
        HeaderBatchCodec.pack(parallel(paths.size) { i -> runCatching { stream(paths[i]).use { it.readUpTo(n) } }.getOrNull() })

    private fun stream(path: String) = ParcelFileDescriptor.AutoCloseInputStream(open(path) ?: throw FileNotFoundException(path))

    override fun openRead(path: String): ParcelFileDescriptor? = open(path)

    private fun open(path: String): ParcelFileDescriptor? {
        if (!tree.covers(path)) return FileOpsImpl.openRead(path)
        return try {
            tree.open(path)
        } catch (_: FileNotFoundException) {
            null
        } catch (e: Exception) {
            onFailure("open", e)
            null
        }
    }

    override fun statFiles(paths: Array<String>): Array<String> = parallel(paths.size) { i -> state(paths[i]) }.toTypedArray()

    private fun state(path: String): String {
        if (!tree.covers(path)) return FileOpsImpl.statFiles(arrayOf(path)).single()
        return try {
            state(tree.stat(path))
        } catch (_: FileNotFoundException) {
            "M"
        } catch (e: Exception) {
            onFailure("stat", e)
            "E"
        }
    }

    private fun state(entry: DocumentTree.Entry): String =
        if (entry.directory) "O" else "S|${entry.size}|${entry.mtimeMs}|${entry.size}:${entry.modified}"

    private fun matches(path: String, stamp: String): Boolean = state(path).let { it.startsWith("S|") && it.substringAfterLast('|') == stamp }

    /** 与按路径读写时一致，只精确到秒 */
    private val DocumentTree.Entry.mtimeMs: Long get() = modified / 1000 * 1000

    /** 目录内容，不存在时为空，没有授权或读不了时为 null，[onError] 得到原因 */
    private fun list(dir: String, onError: (Exception) -> Unit = {}): List<DocumentTree.Entry>? {
        if (!tree.covers(dir)) return null
        return try {
            tree.list(dir)
        } catch (_: FileNotFoundException) {
            emptyList()
        } catch (e: Exception) {
            onFailure("list", e)
            onError(e)
            null
        }
    }

    override fun findFiles(dirs: Array<String>, prefixes: Array<String>): Array<String> {
        val folders = dirs.distinct()
        val listed = folders.zip(parallel(folders.size) { i -> list(folders[i]) }).toMap()
        return dirs.indices.flatMap { i ->
            listed[dirs[i]]?.filter { it.name.startsWith(prefixes[i]) }?.map { "$i|${it.name}|${state(it)}" } ?: listOf("$i||E")
        }.toTypedArray()
    }

    override fun walkFiles(root: String, offset: Int, limit: Int): Array<String> = FileOpsImpl.walkFiles(root, offset, limit, ::collect)

    private fun collect(root: String): Array<String> {
        val found = ArrayList<Pair<String, String>>()
        var unreadable = false
        var level = listOf("")
        repeat(FileOpsImpl.MAX_WALK_DEPTH + 1) {
            val listed = level.zip(parallel(level.size) { i -> list(root + level[i]) })
            level = listed.flatMap { (dir, entries) ->
                if (entries == null) unreadable = true
                val (folders, files) = entries.orEmpty().filterNot { it.name.startsWith('.') }.partition { it.directory }
                files.mapTo(found) { "$dir/${it.name}".drop(1).let { path -> path to "${it.size}|${it.mtimeMs}|$path" } }
                folders.map { "$dir/${it.name}" }
            }
        }
        val entries = found.sortedBy { it.first }.map { it.second }
        return (if (unreadable) listOf("${FileOpsImpl.DIRECTORY_ERROR_MARKER}|$root") + entries else entries).toTypedArray()
    }

    // ---- 删除与改名 ----

    override fun deleteFiles(paths: Array<String>): BooleanArray = parallel(paths.size) { i ->
        if (tree.covers(paths[i])) state(paths[i]) == "M" || delete(paths[i]) else FileOpsImpl.deleteFiles(arrayOf(paths[i])).single()
    }.toBooleanArray()

    override fun deleteFilesChecked(paths: Array<String>, stamps: Array<String>): BooleanArray = parallel(paths.size) { i ->
        if (tree.covers(paths[i])) matches(paths[i], stamps[i]) && delete(paths[i])
        else FileOpsImpl.deleteFilesChecked(arrayOf(paths[i]), arrayOf(stamps[i])).single()
    }.toBooleanArray()

    private fun delete(path: String): Boolean = try {
        tree.delete(path)
        true
    } catch (_: FileNotFoundException) {
        false
    } catch (e: Exception) {
        onFailure("delete", e)
        false
    }

    /** 授权的目录里只能在同一目录改名，进出它要由调用方改为复制 */
    override fun moveFilesChecked(sources: Array<String>, targets: Array<String>, stamps: Array<String>): BooleanArray = BooleanArray(sources.size) { i ->
        val (from, to) = sources[i] to targets[i]
        when {
            !tree.covers(from) && !tree.covers(to) -> FileOpsImpl.moveFilesChecked(arrayOf(from), arrayOf(to), arrayOf(stamps[i])).single()
            !tree.covers(from) || from.substringBeforeLast('/') != to.substringBeforeLast('/') -> false
            !matches(from, stamps[i]) || state(to) != "M" -> false
            else -> try {
                tree.rename(from, to.substringAfterLast('/'))
                true
            } catch (e: Exception) {
                onFailure("rename", e)
                false
            }
        }
    }

    // ---- 写回 ----

    override fun replaceFileChecked(target: String, content: ParcelFileDescriptor, backup: String, stamp: String, mtimeMs: Long): Int {
        if (!tree.covers(target)) return super.replaceFileChecked(target, content, backup, stamp, mtimeMs)
        if (!matches(target, stamp)) return FileOpsImpl.REPLACE_CHANGED
        if (backup.isNotEmpty()) try {
            copyOut(target, File(backup))
        } catch (e: Exception) {
            return FileOpsImpl.writeFailure(e)
        }
        val result = put(target, ParcelFileDescriptor.AutoCloseInputStream(content), stamp)
        if (result != FileOpsImpl.REPLACE_OK && backup.isNotEmpty()) File(backup).delete()
        return result
    }

    override fun restoreFileChecked(backup: String, target: String, stamp: String, mtimeMs: Long): Int {
        if (!tree.covers(target)) return super.restoreFileChecked(backup, target, stamp, mtimeMs)
        val copy = File(backup)
        if (!copy.isFile) return FileOpsImpl.REPLACE_MISSING
        return put(target, copy.inputStream(), stamp).also { if (it == FileOpsImpl.REPLACE_OK) copy.delete() }
    }

    override fun writeFileChecked(target: String, content: ParcelFileDescriptor, mtimeMs: Long): Int {
        if (!tree.covers(target)) return super.writeFileChecked(target, content, mtimeMs)
        return try {
            put(target, ParcelFileDescriptor.AutoCloseInputStream(content), stamp = "")
        } catch (e: Exception) {
            onFailure("write", e)
            delete(target + FileOpsImpl.TEMP_SUFFIX)
            FileOpsImpl.writeFailure(e)
        }
    }

    /**
     * 把 [content] 放到 [target]。[stamp] 非空时核对后换掉现有的文件，为空时要求那里没有文件。
     * 新内容先完整写成旁边的临时文件；旧文件删掉后改名出错就抛出去，由启动对账接着改名
     */
    private fun put(target: String, content: InputStream, stamp: String): Int {
        val temp = target + FileOpsImpl.TEMP_SUFFIX
        fun unchanged() = if (stamp.isEmpty()) state(target) == "M" else matches(target, stamp)
        try {
            if (!unchanged()) return FileOpsImpl.REPLACE_CHANGED
            content.use { write(temp, it) }
            if (!unchanged()) {
                delete(temp)
                return FileOpsImpl.REPLACE_CHANGED
            }
            if (stamp.isNotEmpty()) tree.delete(target)
        } catch (e: Exception) {
            onFailure("write", e)
            delete(temp)
            return FileOpsImpl.writeFailure(e)
        }
        tree.rename(temp, target.substringAfterLast('/'))
        return FileOpsImpl.REPLACE_OK
    }

    private fun write(path: String, content: InputStream) {
        // 上次中断留下的
        if (state(path) != "M") tree.delete(path)
        ensureDirectory(path.substringBeforeLast('/'))
        tree.create(path, directory = false)
        tree.open(path, write = true).use { file ->
            val output = FileOutputStream(file.fileDescriptor)
            content.copyTo(output, COPY_BUFFER)
            output.fd.sync()
        }
    }

    /** 恢复时原来的目录可能已经不在，逐级补建。同时建会多出一个「名字 (1)」，所以排队 */
    @Synchronized
    private fun ensureDirectory(dir: String) {
        if (state(dir) != "M") return
        ensureDirectory(dir.substringBeforeLast('/'))
        tree.create(dir, directory = true)
    }

    /** 复制到应用自己的 [copy]，已存在时失败 */
    private fun copyOut(path: String, copy: File) {
        copy.parentFile?.mkdirs()
        stream(path).use { source ->
            if (!copy.createNewFile()) throw IOException("${copy.path} 已存在")
            try {
                FileOutputStream(copy).use { output ->
                    source.copyTo(output, COPY_BUFFER)
                    output.fd.sync()
                }
            } catch (e: IOException) {
                copy.delete()
                throw e
            }
        }
    }

    // ---- QQ 缓存页 ----

    override fun pathStats(paths: Array<String>): LongArray =
        parallel(paths.size) { i -> measure(paths[i]).let { listOf(it.state, it.files, it.bytes) } }.flatten().toLongArray()

    override fun largestChildren(dir: String, limit: Int): Array<String> {
        val entries = list(dir).orEmpty()
        val sizes = parallel(entries.size) { i -> entries[i].let { if (it.directory) measure("$dir/${it.name}") else FileOpsImpl.Tree(files = 1, bytes = it.size) } }
        return entries.zip(sizes).sortedByDescending { it.second.bytes }.take(limit)
            .map { (entry, size) -> "${if (entry.directory) 'D' else 'F'}|${size.files}|${size.bytes}|${entry.name}" }.toTypedArray()
    }

    /** 系统递归删除子目录，删掉多少按前后的差算 */
    override fun clearQqCache(paths: Array<String>): LongArray = paths.flatMap { path ->
        if (!QqCacheTargets.isTarget(path) || !tree.covers(path)) return@flatMap listOf(-1L, 0L, 0L)
        val before = measure(path)
        if (state(path).startsWith("S|")) {
            delete(path)
        } else {
            val entries = list(path).orEmpty()
            parallel(entries.size) { i -> delete("$path/${entries[i].name}") }
        }
        val after = measure(path)
        listOf(before.files - after.files, before.bytes - after.bytes, after.files)
    }.toLongArray()

    private fun measure(path: String): FileOpsImpl.Tree {
        if (!tree.covers(path)) return FileOpsImpl.Tree(FileOpsImpl.PATH_DENIED)
        val root = state(path)
        if (root == "M") return FileOpsImpl.Tree(FileOpsImpl.PATH_MISSING)
        if (root.startsWith("S|")) return FileOpsImpl.Tree(files = 1, bytes = root.split('|')[1].toLong())
        val total = FileOpsImpl.Tree()
        val pending = ArrayDeque(listOf(path))
        while (pending.isNotEmpty()) {
            val dir = pending.removeLast()
            val entries = list(dir) ?: if (dir == path) return FileOpsImpl.Tree(FileOpsImpl.PATH_DENIED) else continue
            for (entry in entries) {
                if (entry.directory) {
                    pending += "$dir/${entry.name}"
                } else {
                    total.files++
                    total.bytes += entry.size
                }
            }
        }
        return total
    }

    private companion object {
        /** 系统那一端最多同时处理十几个请求 */
        const val THREADS = 8
        const val COPY_BUFFER = 256 * 1024
    }
}

/** 最多读 [n] 字节，没有内容时为 null */
private fun InputStream.readUpTo(n: Int): ByteArray? {
    val buffer = ByteArray(n)
    var total = 0
    while (total < n) {
        val read = read(buffer, total, n - total)
        if (read < 0) break
        total += read
    }
    return if (total == 0) null else buffer.copyOf(total)
}
