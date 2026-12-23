package com.xjw.qalbum.log

/**
 * 日志脱敏：去掉 QQ 的 uid、QQ 号与群号、账号目录名、收到的文件名、长哈希与邮箱，保留其余路径、大小与耗时，
 * 仍能据此排查问题
 */
object LogRedactor {

    private val rules = listOf(
        // uid：u_ 加 22 位
        Regex("""(?<![A-Za-z0-9])u_[A-Za-z0-9_-]{8,}""") to "u_***",
        // 账号目录：nt_qq_ 加 uid 的 MD5
        Regex("""nt_qq_[0-9A-Fa-f]{8,}""") to "nt_qq_***",
        // files/uid/<QQ 号>###<uid>
        Regex("""\d{5,12}###""") to "***###",
        // 路径里整段为 5–12 位数字的，多是 QQ 号或群号
        Regex("""(?<=/)\d{5,12}(?=/|$|[\s:'"),;])""") to "***",
        // 收到的文件名
        Regex("""(QQfile_recv/)[^\s:'"(),;]+""") to "$1***",
        // 键值形式的 QQ 号与 uid
        Regex("""(?i)\b(uin|peer_?uid|sender_?uid|self_?uid|group_?code|troop_?uin)(\s*[=:]\s*)[^\s,;)\]}]+""") to "$1$2***",
        // MD5、SHA、安装 ID 等长哈希
        Regex("""(?<![0-9A-Fa-f])[0-9A-Fa-f]{32,}(?![0-9A-Fa-f])""") to "<hash>",
        Regex("""[\w.+-]+@[\w-]+(\.[\w-]+)+""") to "<email>",
    )

    fun redact(text: String): String =
        if (text.length < MIN_LENGTH) text else rules.fold(text) { current, (regex, replacement) -> regex.replace(current, replacement) }

    /** 更短的不会有要去掉的内容 */
    private const val MIN_LENGTH = 7
}
