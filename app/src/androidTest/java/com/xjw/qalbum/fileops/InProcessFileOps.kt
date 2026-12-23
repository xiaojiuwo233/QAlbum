package com.xjw.qalbum.fileops

/** 在测试进程里执行特权文件操作。[renames] 为假时像 Shizuku 那样不能改名移进回收站，只能复制 */
internal class InProcessFileOps(private val renames: Boolean = true) : FileOpsBinder() {
    override fun moveFilesChecked(sources: Array<String>, targets: Array<String>, stamps: Array<String>): BooleanArray =
        if (renames) super.moveFilesChecked(sources, targets, stamps) else BooleanArray(sources.size)
    override fun allowRenameInto(dir: String): Int = if (renames) super.allowRenameInto(dir) else 0
}

internal fun inProcessFiles(renames: Boolean = true) = BoundFileOps(InProcessFileOps(renames)) {}
