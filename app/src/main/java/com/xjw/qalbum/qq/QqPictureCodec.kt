package com.xjw.qalbum.qq

import com.google.protobuf.CodedInputStream
import com.google.protobuf.WireFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val HEX_DIGITS = "0123456789abcdef".toCharArray()

/** 小写十六进制；每张图要算几次，不能用逐字节格式化 */
internal fun ByteArray.toHex(): String {
    val chars = CharArray(size * 2)
    for (index in indices) {
        val value = this[index].toInt() and 0xff
        chars[index * 2] = HEX_DIGITS[value ushr 4]
        chars[index * 2 + 1] = HEX_DIGITS[value and 0x0f]
    }
    return String(chars)
}

private fun digest(parts: Array<out String>): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(parts.joinToString("\u0000").toByteArray())

internal fun opaqueKey(vararg parts: String): String = digest(parts).toHex()

/** [opaqueKey] 的前 64 位，消息多，只存这么长 */
internal fun messageKey(vararg parts: String): Long = ByteBuffer.wrap(digest(parts)).long

internal fun md5Hex(value: String): String = MessageDigest.getInstance("MD5")
    .digest(value.toByteArray()).toHex()

data class QqCipherHeader(val random: String, val hmac: String, val kdf: String) {
    fun password(uid: String): ByteArray = md5Hex(md5Hex(uid) + random).toByteArray()

    companion object {
        const val SIZE = 1024
        fun decode(header: ByteArray): QqCipherHeader {
            require(header.size == SIZE) { "QQ 数据库文件头不完整" }
            val magic = "QQ_NT DB".toByteArray()
            val offset = (0..64).firstOrNull { start -> magic.indices.all { header[start + it] == magic[it] } }
                ?: error("尚不支持此 QQ 数据库格式")
            val length = ByteBuffer.wrap(header, offset + 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
            require(length in 1..(SIZE - offset - 12)) { "QQ 数据库文件头无效" }
            val input = CodedInputStream.newInstance(header, offset + 12, length)
            var random: String? = null
            var hmac = "HMAC_SHA1"
            var kdf = "PBKDF2_HMAC_SHA512"
            while (!input.isAtEnd) {
                val tag = input.readTag()
                if (tag == 0) break
                if (WireFormat.getTagWireType(tag) == WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    val field = WireFormat.getTagFieldNumber(tag)
                    val value = input.readBytes().toStringUtf8()
                    if (field == 2) random = value
                    if (field == 4 && value in setOf("HMAC_SHA1", "HMAC_SHA256", "HMAC_SHA512")) hmac = value
                    if (value in setOf("PBKDF2_HMAC_SHA1", "PBKDF2_HMAC_SHA256", "PBKDF2_HMAC_SHA512")) kdf = value
                } else if (!input.skipField(tag)) break
            }
            require(!random.isNullOrBlank() && random.length <= 64) { "QQ 数据库密钥参数缺失" }
            return QqCipherHeader(random, hmac, kdf)
        }
    }
}

/** 消息里的一张图；[picType]、[picSubType] 的含义见 QqOriginEntity，[original] 为以「原图」发送 */
data class QqPictureElement(
    val elementId: String,
    val md5s: Set<String>,
    val paths: Set<String>,
    val picType: Int = 0,
    val picSubType: Int = -1,
    val original: Boolean = false,
)
internal data class QqDecodedElements(val pictures: List<QqPictureElement>, val hasForward: Boolean)

/** 解析消息里的图片段与转发标记，不处理正文、链接、文件与视频 */
object QqPictureCodec {
    const val MAX_MESSAGE_BYTES = 1024 * 1024

    /** 图片类型与「原图」标记 */
    const val PIC_TYPE_FIELD = 45416
    const val ORIGINAL_FIELD = 45418

    /** 图片子类型，同一段里可能出现多次，取非 0 的值 */
    const val PIC_SUB_TYPE_FIELD = 45003

    /** 图片摘要，表情为「[动画表情]」 */
    const val SUMMARY_FIELD = 45815
    private val STICKER_SUMMARY = "[动画表情]".toByteArray()

    private const val FORWARD_APP = "com.tencent.multimsg"

    /** 解析规则的版本，加一后会重新完整读取一次 */
    const val PARSE_VERSION = 2

    internal fun decodeElements(blob: ByteArray): QqDecodedElements {
        require(blob.size <= MAX_MESSAGE_BYTES) { "消息段过大" }
        val input = CodedInputStream.newInstance(blob)
        val pictures = mutableListOf<QqPictureElement>()
        var hasForward = false
        while (!input.isAtEnd) {
            val tag = input.readTag()
            if (tag == 0) break
            // 旧版为 48000
            val field = WireFormat.getTagFieldNumber(tag)
            if ((field == 40800 || field == 48000) && WireFormat.getTagWireType(tag) == 2) {
                val element = decodeElementInfo(input.readByteArray())
                element.picture?.let(pictures::add)
                hasForward = hasForward || element.hasForward
            } else if (!input.skipField(tag)) break
        }
        return QqDecodedElements(pictures, hasForward)
    }

    internal fun decodeElement(bytes: ByteArray, offset: Int, length: Int): QqPictureElement? =
        decodeElementInfo(bytes, offset, length).picture

    private data class ElementInfo(val hasForward: Boolean, val picture: QqPictureElement?)

    private fun decodeElementInfo(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): ElementInfo {
        val input = CodedInputStream.newInstance(bytes, offset, length)
        var type = 0
        var id = ""
        val md5s = linkedSetOf<String>()
        val paths = linkedSetOf<String>()
        var forwardApp = false
        var picType = 0
        var picSubType = -1
        var original = false
        var stickerSummary = false
        while (!input.isAtEnd) {
            val tag = input.readTag()
            if (tag == 0) break
            val field = WireFormat.getTagFieldNumber(tag)
            val wire = WireFormat.getTagWireType(tag)
            when {
                field == 45001 && wire == 0 -> id = input.readUInt64().toString()
                field == 45002 && wire == 0 -> type = input.readInt32()
                field == PIC_TYPE_FIELD && wire == 0 -> picType = input.readInt64().toInt()
                field == ORIGINAL_FIELD && wire == 0 -> original = input.readInt64() != 0L
                field == PIC_SUB_TYPE_FIELD && wire == 0 -> {
                    val value = input.readInt64().toInt()
                    if (picSubType <= 0) picSubType = value
                }
                field == SUMMARY_FIELD && wire == 2 -> if (input.readByteArray().contentEquals(STICKER_SUMMARY)) stickerSummary = true
                (field == 45406 || field == 45424) && WireFormat.getTagWireType(tag) == 2 -> {
                    decodeMd5(input.readByteArray())?.let(md5s::add)
                }
                field == 45403 && WireFormat.getTagWireType(tag) == 2 -> paths += input.readStringRequireUtf8()
                field == 47901 && WireFormat.getTagWireType(tag) == 2 -> {
                    // 新式合并转发用卡片表示，只看应用标识
                    val metadata = input.readByteArray().toString(Charsets.UTF_8)
                    forwardApp = FORWARD_APP in metadata && try {
                        val app = (Json.parseToJsonElement(metadata) as? JsonObject)?.get("app") as? JsonPrimitive
                        app?.content == FORWARD_APP
                    } catch (_: IllegalArgumentException) { false }
                }
                else -> if (!input.skipField(tag)) break
            }
        }
        // 没有子类型、摘要是「[动画表情]」的也算表情
        if (stickerSummary && picSubType <= 0) picSubType = 1
        val picture = if (type == 2 && md5s.isNotEmpty()) QqPictureElement(id, md5s, paths, picType, picSubType, original) else null
        return ElementInfo(type == 16 || (type == 10 && forwardApp), picture)
    }

    private val MD5_TEXT = Regex("[0-9a-fA-F]{32}")

    private fun decodeMd5(bytes: ByteArray): String? {
        if (bytes.size == 16) return bytes.toHex()
        val text = bytes.toString(Charsets.US_ASCII).trim()
        return text.takeIf { it.matches(MD5_TEXT) }?.lowercase(Locale.ROOT)
    }
}
