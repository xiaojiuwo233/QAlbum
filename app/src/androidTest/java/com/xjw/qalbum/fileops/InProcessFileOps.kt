package com.xjw.qalbum.fileops

import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** 在测试进程里执行特权文件操作。[renames] 为假时像 Shizuku 那样不能改名移进回收站，只能复制 */
internal class InProcessFileOps(private val renames: Boolean = true) : FileOpsBinder() {
    override fun moveFilesChecked(sources: Array<String>, targets: Array<String>, stamps: Array<String>): BooleanArray =
        if (renames) super.moveFilesChecked(sources, targets, stamps) else BooleanArray(sources.size)
    override fun allowRenameInto(dir: String): Int = if (renames) super.allowRenameInto(dir) else 0
}

internal fun inProcessFiles(renames: Boolean = true) = BoundFileOps(InProcessFileOps(renames)) {}

/** 用 [root] 下的普通文件模拟系统的文档接口：写入的时间就是当时，改名与新建都不覆盖 */
internal open class FileDocumentTree(private val root: File) : DocumentTree {
    override fun covers(path: String) = path == root.path || path.startsWith(root.path + "/")

    override fun stat(path: String): DocumentTree.Entry = entry(File(path).also { if (!it.exists()) throw FileNotFoundException(path) })

    override fun list(path: String): List<DocumentTree.Entry> {
        stat(path)
        return File(path).listFiles()?.map(::entry) ?: throw SecurityException(path)
    }

    private fun entry(file: File) = DocumentTree.Entry(file.name, file.isDirectory, file.length(), file.lastModified())

    override fun open(path: String, write: Boolean): ParcelFileDescriptor {
        stat(path)
        return ParcelFileDescriptor.open(File(path), if (write) ParcelFileDescriptor.MODE_WRITE_ONLY else ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun create(path: String, directory: Boolean) {
        if (!File(path).run { if (directory) mkdir() else createNewFile() }) throw IOException(path)
    }

    override fun rename(path: String, name: String) {
        val target = File(File(path).parentFile, name)
        if (target.exists() || !File(path).renameTo(target)) throw IOException(path)
    }

    override fun delete(path: String) {
        stat(path)
        if (!File(path).deleteRecursively()) throw IOException(path)
    }
}

/** 直接访问在 Android 11 起的文件操作 */
internal fun documentFiles(root: File) = BoundFileOps(DocumentFileOps(FileDocumentTree(root))) {}
