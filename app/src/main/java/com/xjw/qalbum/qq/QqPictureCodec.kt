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

/**
 * 小写十六进制，与逐字节 `"%02x".format` 的结果相同。读取来源时每张图要算几个键和 MD5：逐字节格式化
 * 一个键就要几十微秒（每个字节建一个格式化器），几百万张图时占掉读取的一大半时间。
 */
internal fun ByteArray.toHex(): String {
    val chars = CharArray(size * 2)
    for (index in indices) {
        val value = this[index].toInt() and 0xff
        chars[index * 2] = HEX_DIGITS[value ushr 4]
        chars[index * 2 + 1] = HEX_DIGITS[value and 0x0f]
    }
    return String(chars)
}

internal fun opaqueKey(vararg parts: String): String = MessageDigest.getInstance("SHA-256")
    .digest(parts.joinToString("\u0000").toByteArray()).toHex()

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
            require(!random.isNullOrBlank() && random!!.length <= 64) { "QQ 数据库密钥参数缺失" }
            return QqCipherHeader(random!!, hmac, kdf)
        }
    }
}

/**
 * 消息里的一张图：[picType] 为消息记录的图片类型（1000 JPG、1001 PNG、2000 GIF 等，0 = 没有），
 * [picSubType] 为子类型（0 普通图片，1–5、7–15 为 QQ 按表情显示的各类；没有这个字段为 -1），
 * [original] 为以「原图」发送。
 */
data class QqPictureElement(
    val elementId: String,
    val md5s: Set<String>,
    val paths: Set<String>,
    val picType: Int = 0,
    val picSubType: Int = -1,
    val original: Boolean = false,
)
internal data class QqDecodedElements(val pictures: List<QqPictureElement>, val hasForward: Boolean)

/** 只读取图片消息段和转发类型标记；正文、链接、文件、视频均不进入来源索引。 */
object QqPictureCodec {
    const val MAX_MESSAGE_BYTES = 1024 * 1024

    /** PicElement 的图片类型与「原图」标记（9.2.50 字段描述与公开解码资料一致） */
    const val PIC_TYPE_FIELD = 45416
    const val ORIGINAL_FIELD = 45418

    /**
     * 图片子类型（表情等）。真机日志（5 万个图片段）里 45003 的取值只有 0 / 1 / 2 / 7 / 11 / 13，正好落在 QQ
     * 判断表情的集合（1–5、7–15）里，且与摘要「[动画表情]」高度重合；同一段里可能出现不止一次，取非 0 的值。
     */
    const val PIC_SUB_TYPE_FIELD = 45003

    /** 图片摘要：表情为「[动画表情]」（普通图片为空），没有子类型时也据此认作表情 */
    const val SUMMARY_FIELD = 45815
    private val STICKER_SUMMARY = "[动画表情]".toByteArray()

    /** 解析规则的版本：子类型等新读出的字段要重新完整读取一次，旧来源才补得上 */
    const val PARSE_VERSION = 2

    fun decode(blob: ByteArray): List<QqPictureElement> = decodeElements(blob).pictures

    internal fun decodeElements(blob: ByteArray, stats: QqPictureFieldStats? = null): QqDecodedElements {
        require(blob.size <= MAX_MESSAGE_BYTES) { "消息段过大" }
        val input = CodedInputStream.newInstance(blob)
        val pictures = mutableListOf<QqPictureElement>()
        var hasForward = false
        while (!input.isAtEnd) {
            val tag = input.readTag()
            if (tag == 0) break
            // 9.2.66 实测是重复 40800 消息段；旧版资料中也有 48000，均直接包含 MsgElement。
            if (WireFormat.getTagFieldNumber(tag) in setOf(40800, 48000) && WireFormat.getTagWireType(tag) == 2) {
                val element = decodeElementInfo(input.readByteArray(), stats = stats)
                element.picture?.let(pictures::add)
                hasForward = hasForward || element.hasForward
            } else if (!input.skipField(tag)) break
        }
        return QqDecodedElements(pictures, hasForward)
    }

    internal fun decodeElement(bytes: ByteArray, offset: Int, length: Int): QqPictureElement? =
        decodeElementInfo(bytes, offset, length).picture

    private data class ElementInfo(val hasForward: Boolean, val picture: QqPictureElement?)

    private fun decodeElementInfo(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size,
        stats: QqPictureFieldStats? = null,
    ): ElementInfo {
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
        // 诊断统计（只在 stats 要的时候收集，见 QqPictureFieldStats）
        val varints = if (stats?.wants() == true) ArrayList<Pair<Int, Long>>() else null
        val blobs = if (varints != null) ArrayList<Pair<Int, ByteArray>>() else null
        while (!input.isAtEnd) {
            val tag = input.readTag()
            if (tag == 0) break
            val field = WireFormat.getTagFieldNumber(tag)
            val wire = WireFormat.getTagWireType(tag)
            when {
                field == 45001 && wire == 0 -> id = input.readUInt64().toString()
                field == 45002 && wire == 0 -> type = input.readInt32()
                wire == 0 && (field == PIC_TYPE_FIELD || field == ORIGINAL_FIELD || field == PIC_SUB_TYPE_FIELD ||
                    (varints != null && field in DIAGNOSTIC_FIELDS)) -> {
                    val value = input.readInt64()
                    if (field == PIC_TYPE_FIELD) picType = value.toInt()
                    if (field == ORIGINAL_FIELD) original = value != 0L
                    if (field == PIC_SUB_TYPE_FIELD && picSubType <= 0) picSubType = value.toInt()
                    varints?.add(field to value)
                }
                field == SUMMARY_FIELD && wire == 2 -> {
                    val bytes = input.readByteArray()
                    if (bytes.contentEquals(STICKER_SUMMARY)) stickerSummary = true
                    blobs?.add(field to bytes)
                }
                (field == 45406 || field == 45424) && WireFormat.getTagWireType(tag) == 2 -> {
                    decodeMd5(input.readByteArray())?.let(md5s::add)
                }
                field == 45403 && WireFormat.getTagWireType(tag) == 2 -> paths += input.readStringRequireUtf8()
                field == 47901 && WireFormat.getTagWireType(tag) == 2 -> {
                    // 新式合并转发可使用 Ark 卡片；只匹配 app 标识，忽略卡片中的展示正文。
                    val metadata = input.readByteArray().toString(Charsets.UTF_8)
                    forwardApp = try {
                        val app = (Json.parseToJsonElement(metadata) as? JsonObject)?.get("app") as? JsonPrimitive
                        app?.content == "com.tencent.multimsg"
                    } catch (_: IllegalArgumentException) { false }
                }
                blobs != null && wire == 2 && field in DIAGNOSTIC_FIELDS -> blobs += field to input.readByteArray()
                else -> if (!input.skipField(tag)) break
            }
        }
        if (type == 2 && varints != null && blobs != null) stats?.record(picType, varints, blobs)
        // 子类型没标表情、摘要却是「[动画表情]」的，也按表情算
        if (stickerSummary && picSubType <= 0) picSubType = 1
        val picture = if (type == 2 && md5s.isNotEmpty()) QqPictureElement(id, md5s, paths, picType, picSubType, original) else null
        return ElementInfo(type == 16 || (type == 10 && forwardApp), picture)
    }

    /** 诊断统计看的字段：图片段里除消息段 ID / 类型、MD5、路径之外的 45xxx 字段 */
    private val DIAGNOSTIC_FIELDS = 45003..45999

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

    /**
     * QQ 发图时按原文件名的后缀另存的版本：发送本地图片（包括把别人的图另存后转发）时 QQ 把原文件名交给内核
     * （MsgUtil 的 createPicElement 把 sourcePath 的文件名传进 RichMediaFilePathInfo），缓存名后面跟上原后缀，
     * 如 `Cache_xxx.png`、`Cache_xxx.gif`。与不带后缀的同名文件是同一张图（同一个 MD5），按别名处理。
     */
    val ALIAS_EXTENSIONS = listOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic")

    /** 去掉别名后缀后的结束位置：文件名以 [ALIAS_EXTENSIONS] 之一结尾时是点的位置，否则是 [path] 的长度 */
    fun aliasStemEnd(path: String): Int {
        val dot = path.lastIndexOf('.')
        if (dot <= path.lastIndexOf('/') + 1) return path.length
        val length = path.length - dot - 1
        if (length !in 3..4) return path.length
        return if (ALIAS_EXTENSIONS.any { it.length == length && path.regionMatches(dot + 1, it, 0, length, ignoreCase = true) }) dot else path.length
    }

    /** [path] 是别名（带后缀的缓存文件）时去掉后缀，否则 null */
    fun aliasStem(path: String): String? = aliasStemEnd(path).takeIf { it < path.length }?.let { path.substring(0, it) }

    /** 去掉别名后缀（没有时原样返回） */
    fun stripAlias(path: String): String = path.substring(0, aliasStemEnd(path))

    private fun crc(text: String): Long {
        var value = -1L
        text.forEach { char -> value = (value shr 8) xor table[((value xor char.code.toLong()) and 255L).toInt()] }
        return value
    }

    /**
     * 同一张图在各目录的文件名 CRC 只差一个与 MD5 无关的常量：CRC 对等长后缀（":" + 32 位 MD5）是线性的，
     * CRC(A:md5) xor CRC(B:md5) = CRC(A:0…0) xor CRC(B:0…0)。以 chatimg 为基准记下各目录的差值。
     */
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
     * 图片家族键：同一张 QQ 图片的 chatimg / chatraw / chatthumb（含 `_hd`、`.jpg` 等别名后缀）以及 Temp 转码缩略图共用一个键
     * （即这张图在 chatimg 下的文件名 CRC），只凭路径算出，不需要读聊天数据库。
     * 不是 `folder:MD5` 命名的文件（旧缓存迁移、导入消息等）返回 null，按独立图片处理。
     *
     * 回填时要对几十万条路径逐个计算，这里直接按下标解析，不切分路径、不走正则。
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
        // 分桶目录是缓存名（不含 _hd 与后缀）的末 3 位
        if (bucketLength != 3 || !path.regionMatches(bucketAt, path, end - 3, 3)) return null
        val negative = path.getOrNull(nameAt + 6) == '-'
        val digitsAt = nameAt + if (negative) 7 else 6
        val digits = end - digitsAt
        // 只认 QQ 自己会写出的规范十六进制（Long.toString(crc, 16)：小写、无前导零、无 -0）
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
        // 16 位时不能越界：正数最大 7fff…，负数最小 -8000…
        val value = when {
            !negative -> magnitude.takeIf { it >= 0 } ?: return null
            magnitude >= 0 || magnitude == Long.MIN_VALUE -> -magnitude
            else -> return null
        }
        return value xor shift
    }

    /**
     * 与 [path] 同一家族的全部候选缓存路径（同一根目录下，不保证存在；Temp 转码缩略图不在其列）。每个版本另带
     * [extensions] 里的别名后缀：默认只带 `.jpg`（读格子小图时逐个尝试，候选越少越快），清理时传 [ALIAS_EXTENSIONS]。
     */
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

    /** [md5] 这张图的家族键：它在 chatimg 下的文件名 CRC（与那个文件的 [familyKey] 相同）；不是 32 位十六进制时为 null */
    fun md5Family(md5: String): Long? =
        if (md5.length == 32 && md5.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) crc("chatimg:" + md5.uppercase(Locale.ROOT)) else null

    /** 这张图各 MD5 的家族键（去重，按 MD5 的顺序） */
    fun families(picture: QqPictureElement): List<Long> = picture.md5s.mapNotNull(::md5Family).distinct()

    /** 家族 [family] 在 [root] 下的 chatimg 路径（同一家族的其他路径由 [familyPaths] 推出） */
    fun familyPath(root: String, family: Long): String {
        val name = "Cache_" + java.lang.Long.toString(family, 16)
        return "${root.trimEnd('/')}/chatimg/${name.takeLast(3)}/$name"
    }

    /**
     * 家族 [family] 在三个缓存目录里的（分桶目录, 文件名前缀）：同一家族的文件都在这三个目录里，文件名以前缀开头
     * （chatthumb 的前缀也是 `_hd` 的前缀，别名再跟后缀）。以前缀开头的不一定同一家族，用 [familyKey] 核对。
     */
    fun familyStems(root: String, family: Long): List<Pair<String, String>> {
        val base = root.trimEnd('/')
        return folders.map { folder ->
            val name = "Cache_" + java.lang.Long.toString(family xor delta.getValue(folder), 16)
            "$base/$folder/${name.takeLast(3)}" to name
        }
    }

    /**
     * 消息里记的本地路径中，推不出 [families] 里家族键的（规范命名的缓存都按家族键关联，这些另外记下）。
     * 只关联已经配置的图片目录，不把任意聊天附件路径作为图片读取入口。
     */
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
