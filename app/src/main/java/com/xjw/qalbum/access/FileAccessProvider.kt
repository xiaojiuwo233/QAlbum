package com.xjw.qalbum.access

import com.xjw.qalbum.domain.model.AccessMode
import com.xjw.qalbum.domain.model.FileInfo
import java.io.InputStream
import java.util.Base64

/**
 * 统一文件访问接口：屏蔽 Shizuku / Root 之间的差异。
 *
 * 实现者必须保证：
 * 1. 所有 IO 操作运行在合适的 Dispatcher（IO）上
 * 2. 路径接受绝对路径形式
 * 3. 操作失败时抛出 [AccessException] 或返回明确的失败值
 */
interface FileAccessProvider {

    /** 当前访问模式 */
    fun getAccessMode(): AccessMode

    /** 该提供者当前是否可用（已授权且能正常工作） */
    suspend fun isAvailable(): Boolean

    /** 路径是否存在 */
    suspend fun exists(path: String): Boolean

    /** 当前身份能否读取并进入目录；路径存在不代表有目录枚举权限。 */
    suspend fun canReadDir(dir: String): Boolean

    /** 读取文件流；调用方负责关闭 */
    suspend fun readFile(path: String): InputStream

    /**
     * 只读取文件的前 [n] 字节（用于 magic bytes 类型探测），读完即关闭。
     * 比 [readFile] 读整流再截断更省 IO（尤其是跨进程场景）。失败返回 null。
     */
    suspend fun readHeader(path: String, n: Int): ByteArray?

    /** 批量读文件头（一次进程 / 命令读一批）：返回与 [paths] 等长、顺序对应的结果，失败/空文件为 null */
    suspend fun readHeaders(paths: List<String>, n: Int): List<ByteArray?>

    /** 获取单个文件的元信息 */
    suspend fun getFileInfo(path: String): FileInfo?

    /** 删除文件，返回是否成功 */
    suspend fun deleteFile(path: String): Boolean

    /** 不覆盖目标的移动：同一个 shell 里 `mv -n` 再复核结果，恢复旧图片时不会盖掉原路径上重新下载的新文件 */
    suspend fun moveFileNoReplace(src: String, dst: String): Boolean
}

class AccessException(message: String) : RuntimeException(message)

/** 单次 shell 批量读文件头的路径数上限 */
internal const val SHELL_HEADER_CHUNK = 200

/** 用单引号包裹并转义，安全拼进 shell 命令 */
internal fun String.shellSingleQuote(): String = "'" + replace("'", "'\\''") + "'"

/** 批量读头输出的分段定界行：含 base64 字母表外的字符，正常数据中不会出现 */
internal const val HEADER_DELIMITER = "----QALBUM-HDR----"

/**
 * 构造一条批量读文件头脚本：逐项 `head -c n | base64`，段间以 [HEADER_DELIMITER] 行分隔，
 * 把每文件一次进程派生压成每批一次。开头探测 base64 可用性，缺失则直接空输出，
 * 让解析侧按段数不符走逐文件兜底（而不是静默产出整批 null）。
 * 整段包进子 shell 并丢弃 stderr：exit 只退出子 shell；Root 走 libsu 常驻 shell，不能改掉它自己的 stderr，
 * 没人读的错误输出写满管道也会卡死整个脚本。
 */
internal fun buildBatchReadHeaderScript(paths: List<String>, n: Int): String = buildString {
    append("(\n")
    append("command -v base64 >/dev/null || exit 127\n")
    for (p in paths) {
        append("head -c ").append(n).append(' ').append(p.shellSingleQuote()).append(" | base64\n")
        append("echo ").append(HEADER_DELIMITER).append('\n')
    }
    append(") 2>/dev/null")
}

/**
 * 解析批量读头脚本输出：按定界行切段、段内 base64 多行拼接后解码，
 * 失败/空文件为 null。段数与 [expected] 不符（输出被截断、base64 不可用）返回 null，
 * 由调用方逐文件兜底。
 */
internal fun parseBatchHeaderOutput(out: String, expected: Int): List<ByteArray?>? {
    val result = ArrayList<ByteArray?>(expected)
    val sb = StringBuilder()
    for (line in out.lineSequence()) {
        val t = line.trim()
        if (t == HEADER_DELIMITER) {
            if (result.size >= expected) return null
            result.add(
                runCatching { Base64.getDecoder().decode(sb.toString()) }
                    .getOrNull()?.takeIf { it.isNotEmpty() }
            )
            sb.setLength(0)
        } else if (t.isNotEmpty()) {
            sb.append(t)
        }
    }
    return if (result.size == expected) result else null
}

/**
 * 解析 `stat -c '%s|%Y|%n'` 的一行输出：`size|mtimeSec|/full/path`。path 放行尾，limit 切分容忍路径里的 '|'。
 */
internal fun parseShellStatLine(line: String): FileInfo? {
    if (line.isBlank()) return null
    val parts = line.split('|', limit = 3)
    if (parts.size < 3) return null
    val size = parts[0].trim().toLongOrNull() ?: 0L
    val mtimeSec = parts[1].trim().toLongOrNull() ?: 0L
    val path = parts[2]
    if (path.isEmpty()) return null
    return FileInfo(
        path = path,
        name = path.substringAfterLast('/'),
        size = size,
        lastModified = mtimeSec * 1000L,
    )
}
