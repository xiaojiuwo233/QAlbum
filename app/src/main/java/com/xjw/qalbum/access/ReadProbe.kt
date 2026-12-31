package com.xjw.qalbum.access

import com.xjw.qalbum.fileops.IFileOps

/**
 * 判断能不能读到图片：抽几个文件试着打开，有一个打得开就行。
 * 只看目录的权限会误判：有的系统授权后仍读不到，里面的目录与文件也可能是 QQ 以私有权限创建的
 */
internal class ReadProbe {

    /** 上次试读成功的文件 */
    @Volatile
    private var sample: String? = null

    /** [root] 是图片目录；里面还没有图片时，列得出内容就算能读 */
    fun canRead(ops: IFileOps, root: String): Boolean {
        if (sample?.takeIf { it.startsWith("$root/") && opens(ops, it) } != null) return true
        val folders = entries(ops, root) ?: return false
        val tried = folders.filter { it[2] == "O" && it[1] in SOURCES }.mapNotNull { tryRead(ops, "$root/${it[1]}", SAMPLE_DEPTH) }
        return tried.isEmpty() || tried.any { it }
    }

    /** 往下找几个文件试读；没有文件时为 null */
    private fun tryRead(ops: IFileOps, dir: String, depth: Int): Boolean? {
        val entries = entries(ops, dir) ?: return false
        val files = entries.filter { it[2].startsWith("S|") }.take(SAMPLE_FILES)
        if (files.any { opens(ops, "$dir/${it[1]}") }) return true
        var result = if (files.isEmpty()) null else false
        if (depth > 0) for (folder in entries.filter { it[2] == "O" }.take(SAMPLE_FOLDERS)) {
            result = tryRead(ops, "$dir/${folder[1]}", depth - 1) ?: continue
            if (result) return true
        }
        return result
    }

    /** 目录里的各项：序号、名字、状态；读不了时为 null */
    private fun entries(ops: IFileOps, dir: String): List<List<String>>? =
        ops.findFiles(arrayOf(dir), arrayOf("")).map { it.split('|', limit = 3) }.takeIf { list -> list.none { it[1].isEmpty() } }

    private fun opens(ops: IFileOps, path: String): Boolean {
        val file = ops.openRead(path) ?: return false
        file.close()
        sample = path
        return true
    }

    private companion object {
        /** 图库里的图来自这两个目录，缩略图读得到不算 */
        val SOURCES = setOf("chatimg", "chatraw")

        /** 图片在 chatpic/来源/三字符/ 里 */
        const val SAMPLE_DEPTH = 1
        const val SAMPLE_FOLDERS = 8
        const val SAMPLE_FILES = 3
    }
}
