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

object QqCachePaths {
    private val convertedThumbnail = Regex("^(Cache_-?[0-9a-f]+(?:_hd)?)\\.thumb_[0-9]+\\.tmp\\.from_(?:orig|[0-9]+)_avif_aio\\.ready$")
    private val table = LongArray(256) { index ->
        var value = index.toLong()
        repeat(8) { value = if (value and 1L != 0L) (value shr 1) xor -7661587058870466123L else value shr 1 }
        value
    }

    private val folders = listOf("chatimg", "chatraw", "chatthumb")

    /** 发送本地图片时 QQ 会保留原文件的后缀，如 `Cache_xxx.png`，与不带后缀的是同一张图 */
    val ALIAS_EXTENSIONS = listOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic")

    /** 去掉别名后缀后的结束位置，没有时为 [path] 的长度 */
    fun aliasStemEnd(path: String): Int {
        val dot = path.lastIndexOf('.')
        if (dot <= path.lastIndexOf('/') + 1) return path.length
        val length = path.length - dot - 1
        if (length !in 3..4) return path.length
        return if (ALIAS_EXTENSIONS.any { it.length == length && path.regionMatches(dot + 1, it, 0, length, ignoreCase = true) }) dot else path.length
    }

    fun stripAlias(path: String): String = path.substring(0, aliasStemEnd(path))

    private fun crc(text: String): Long {
        var value = -1L
        text.forEach { char -> value = (value shr 8) xor table[((value xor char.code.toLong()) and 255L).toInt()] }
        return value
    }

    /** 同一张图在各目录的文件名 CRC 只差一个常量：CRC 对等长的后缀是线性的。以 chatimg 为基准 */
    private val delta: Map<String, Long> = "0".repeat(32).let { zeros ->
        folders.associateWith { crc("chatimg:$zeros") xor crc("$it:$zeros") }
    }
    private val rawDelta = delta.getValue("chatraw")
    private val thumbDelta = delta.getValue("chatthumb")

    fun relativePaths(md5: String): List<String> {
        require(md5.matches(Regex("[0-9a-fA-F]{32}")))
        return folders.flatMap { folder ->
            val name = "Cache_" + java.lang.Long.toString(crc(folder + ":" + md5.uppercase(Locale.ROOT)), 16)
            val path = "$folder/${name.takeLast(3)}/$name"
            if (folder == "chatthumb") listOf(path, path + "_hd") else listOf(path)
        }
    }

    /**
     * 家族键：同一张 QQ 图片的原图、预览图、缩略图（含后缀别名与 Temp 转码图）相同，由路径算出，
     * 等于它在 chatimg 下的文件名 CRC。
     * 不是按 MD5 命名的文件为 null。会对几十万条路径调用，所以直接按下标解析
     */
    fun familyKey(path: String): Long? {
        val nameAt = path.lastIndexOf('/') + 1
        if (nameAt == 0) return null
        val bucketAt = path.lastIndexOf('/', nameAt - 2) + 1
        val bucketLength = nameAt - 1 - bucketAt
        if (bucketLength == 4 && (path.startsWith("Temp", bucketAt) || path.startsWith("temp", bucketAt))) {
            return convertedThumbnailSource(path.substring(nameAt))?.let(::familyKey)
        }
        if (bucketAt == 0) return null
        val folderAt = path.lastIndexOf('/', bucketAt - 2) + 1
        val folderLength = bucketAt - 1 - folderAt
        val thumb = folderLength == 9 && path.startsWith("chatthumb", folderAt)
        val shift = when {
            thumb -> thumbDelta
            folderLength == 7 && path.startsWith("chatimg", folderAt) -> 0L
            folderLength == 7 && path.startsWith("chatraw", folderAt) -> rawDelta
            else -> return null
        }
        if (!path.startsWith("Cache_", nameAt)) return null
        val stemEnd = aliasStemEnd(path)
        val hd = stemEnd >= 3 && path.regionMatches(stemEnd - 3, "_hd", 0, 3)
        if (hd && !thumb) return null
        val end = if (hd) stemEnd - 3 else stemEnd
        // 目录名是缓存名的末 3 位
        if (bucketLength != 3 || !path.regionMatches(bucketAt, path, end - 3, 3)) return null
        val negative = path.getOrNull(nameAt + 6) == '-'
        val digitsAt = nameAt + if (negative) 7 else 6
        val digits = end - digitsAt
        // 只认 QQ 写出的十六进制：小写，没有前导零
        if (digits !in 1..16 || path[digitsAt] == '0' && (digits > 1 || negative)) return null
        var magnitude = 0L
        for (index in digitsAt until end) {
            val char = path[index]
            val digit = when (char) {
                in '0'..'9' -> char - '0'
                in 'a'..'f' -> char - 'a' + 10
                else -> return null
            }
            magnitude = (magnitude shl 4) or digit.toLong()
        }
        // 16 位时可能越界
        val value = when {
            !negative -> magnitude.takeIf { it >= 0 } ?: return null
            magnitude >= 0 || magnitude == Long.MIN_VALUE -> -magnitude
            else -> return null
        }
        return value xor shift
    }

    /** 与 [path] 同一家族的全部可能路径，不保证存在；每个版本另带 [extensions] 里的后缀 */
    fun familyPaths(path: String, extensions: List<String> = listOf("jpg")): List<String> {
        val key = familyKey(path) ?: return emptyList()
        val parts = path.split('/')
        val depth = if (parts[parts.size - 2] == "Temp" || parts[parts.size - 2] == "temp") 2 else 3
        val base = parts.dropLast(depth).joinToString("/")
        return folders.flatMap { folder ->
            val name = "Cache_" + java.lang.Long.toString(key xor delta.getValue(folder), 16)
            val variant = "$base/$folder/${name.takeLast(3)}/$name"
            val variants = if (folder == "chatthumb") listOf(variant, variant + "_hd") else listOf(variant)
            variants.flatMap { variant -> listOf(variant) + extensions.map { "$variant.$it" } }
        }
    }

    /** [md5] 的家族键，不是 32 位十六进制时为 null */
    fun md5Family(md5: String): Long? =
        if (md5.length == 32 && md5.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) crc("chatimg:" + md5.uppercase(Locale.ROOT)) else null

    /** 这张图各 MD5 的家族键，去重 */
    fun families(picture: QqPictureElement): List<Long> = picture.md5s.mapNotNull(::md5Family).distinct()

    /** 家族 [family] 在三个目录里的目录与文件名前缀；以前缀开头的未必同一家族，要用 [familyKey] 核对 */
    fun familyStems(root: String, family: Long): List<Pair<String, String>> {
        val base = root.trimEnd('/')
        return folders.map { folder ->
            val name = "Cache_" + java.lang.Long.toString(family xor delta.getValue(folder), 16)
            "$base/$folder/${name.takeLast(3)}" to name
        }
    }

    /** 消息里推不出 [families] 的本地路径，只要图片目录里的 */
    fun extraPaths(root: String, picture: QqPictureElement, families: Collection<Long>): List<String> {
        val base = root.trimEnd('/')
        return picture.paths.filter { path ->
            path.startsWith("$base/") && path.removePrefix("$base/").split('/').none { it == ".." } && familyKey(path) !in families
        }
    }

    fun convertedThumbnailSource(filename: String): String? {
        val name = convertedThumbnail.matchEntire(filename)?.groupValues?.get(1) ?: return null
        val base = name.removeSuffix("_hd")
        return "chatthumb/${base.takeLast(3)}/$name"
    }
}
