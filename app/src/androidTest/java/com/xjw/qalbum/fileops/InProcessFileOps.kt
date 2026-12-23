package com.xjw.qalbum.fileops

/**
 * 在测试进程里直接调用特权进程用的 [FileOpsImpl]（文件都在本 App 目录下，不需要 Root / Shizuku）。
 * [renames] 为 false 时像 Shizuku 那样改名移不进别的应用目录，只能复制再删。
 */
internal class InProcessFileOps(private val renames: Boolean = true) : FileOpsBinder() {
    override fun moveFilesChecked(sources: Array<String>, targets: Array<String>, stamps: Array<String>): BooleanArray =
        if (renames) super.moveFilesChecked(sources, targets, stamps) else BooleanArray(sources.size)
    override fun allowRenameInto(dir: String): Int = if (renames) super.allowRenameInto(dir) else 0
}

/** 绑定好的进程内文件操作 */
internal fun inProcessFiles(renames: Boolean = true) = BoundFileOps(InProcessFileOps(renames)) {}
