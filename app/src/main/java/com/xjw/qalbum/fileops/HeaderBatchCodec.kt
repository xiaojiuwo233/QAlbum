package com.xjw.qalbum.fileops

import java.io.ByteArrayOutputStream

/**
 * [IFileOps.readHeaders] 的结果格式：每项是 4 字节大端长度（-1 为读不了）加内容。AIDL 不支持 `List<byte[]>`，
 * 所以打包成一个数组
 */
object HeaderBatchCodec {

    fun pack(headers: List<ByteArray?>): ByteArray {
        val out = ByteArrayOutputStream(headers.size * 40)
        for (h in headers) {
            if (h == null) {
                writeInt(out, -1)
            } else {
                writeInt(out, h.size)
                out.write(h)
            }
        }
        return out.toByteArray()
    }

    /** [count] 是请求的文件数；内容不完整时抛 IllegalArgumentException */
    fun unpack(blob: ByteArray, count: Int): List<ByteArray?> {
        val result = ArrayList<ByteArray?>(count)
        var pos = 0
        repeat(count) {
            require(pos + 4 <= blob.size) { "header batch truncated at entry ${result.size}" }
            val len = readInt(blob, pos)
            pos += 4
            if (len < 0) {
                result.add(null)
            } else {
                require(pos + len <= blob.size) { "header batch payload truncated at entry ${result.size}" }
                result.add(blob.copyOfRange(pos, pos + len))
                pos += len
            }
        }
        return result
    }

    private fun writeInt(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun readInt(b: ByteArray, pos: Int): Int =
        ((b[pos].toInt() and 0xFF) shl 24) or
            ((b[pos + 1].toInt() and 0xFF) shl 16) or
            ((b[pos + 2].toInt() and 0xFF) shl 8) or
            (b[pos + 3].toInt() and 0xFF)
}
