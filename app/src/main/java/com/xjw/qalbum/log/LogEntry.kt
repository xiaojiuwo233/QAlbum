package com.xjw.qalbum.log

import android.util.Log

/** 一条日志，内容可能有多行 */
data class LogEntry(
    val timeMillis: Long,
    val pid: Int,
    val tid: Int,
    val level: LogLevel,
    val tag: String,
    val message: String,
)

enum class LogLevel(val char: Char, val priority: Int) {
    V('V', Log.VERBOSE),
    D('D', Log.DEBUG),
    I('I', Log.INFO),
    W('W', Log.WARN),
    E('E', Log.ERROR),
    A('A', Log.ASSERT),
    ;

    companion object {
        fun fromPriority(p: Int): LogLevel = entries.firstOrNull { it.priority == p } ?: I
        fun fromChar(c: Char): LogLevel = when (c) {
            'F' -> A
            else -> entries.firstOrNull { it.char == c } ?: I
        }
    }
}
