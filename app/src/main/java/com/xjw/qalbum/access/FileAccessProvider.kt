package com.xjw.qalbum.access

import com.xjw.qalbum.domain.model.AccessMode
import java.io.InputStream
import java.util.Base64

/** 文件访问接口，屏蔽各访问方式的差异。在 IO 线程执行，路径用绝对路径，失败时抛 [AccessException] 或返回失败值 */
interface FileAccessProvider {

    fun getAccessMode(): AccessMode

    /** 已授权且能正常工作 */
    suspend fun isAvailable(): Boolean

    suspend fun exists(path: String): Boolean

    /** 能不能读到图片目录 [root] 里的图片；目录存在不代表有权限 */
    suspend fun canReadPictures(root: String): Boolean

    /** 由调用方关闭 */
    suspend fun readFile(path: String): InputStream

    /** 读取文件的前 [n] 字节，失败时为 null */
    suspend fun readHeader(path: String, n: Int): ByteArray?

    /** 批量读取文件头，与 [paths] 一一对应，读不到的为 null */
    suspend fun readHeaders(paths: List<String>, n: Int): List<ByteArray?>
}

class AccessException(message: String) : RuntimeException(message)

/** 一条命令读取的文件数 */
internal const val SHELL_HEADER_CHUNK = 200

/** 加单引号并转义，用于拼接 shell 命令 */
internal fun String.shellSingleQuote(): String = "'" + replace("'", "'\\''") + "'"

/** 批量读取时的分段标记，含 base64 用不到的字符，不会与内容混淆 */
internal const val HEADER_DELIMITER = "----QALBUM-HDR----"

/**
 * 批量读取文件头的脚本，每段用 [HEADER_DELIMITER] 分隔；没有 base64 时输出为空，由调用方逐个读取。
 * 放在子 shell 里并丢弃 stderr：没人读的错误输出写满管道会卡住整个脚本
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

/** 解析脚本输出；段数与 [expected] 不符时为 null，由调用方逐个读取 */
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
