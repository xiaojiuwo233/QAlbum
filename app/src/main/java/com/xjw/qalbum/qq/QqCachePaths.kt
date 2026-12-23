package com.xjw.qalbum.qq

import java.util.Locale

/** QQ 图片缓存的路径：文件名由 MD5 算出，同一张图的各个版本归为一个家族 */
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
