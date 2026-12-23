package com.xjw.qalbum.service.indexer

/** 按文件头识别图片格式；QQ 的缓存文件没有扩展名 */
object MagicBytesDetector {

    /** 认格式最少要读的字节数 */
    const val HEADER_BYTES = 32

    enum class ImageType(val mime: String, val isAnimated: Boolean) {
        JPEG("image/jpeg", false),
        PNG("image/png", false),
        GIF("image/gif", true),
        WEBP("image/webp", false),     // 动画 WebP 另由 VP8X 块区分
        WEBP_ANIM("image/webp", true),
        HEIC("image/heic", false),
        HEIF("image/heif", false),
        AVIF("image/avif", false),      // Android 12 起才能解码，低版本上解码失败不代表文件损坏
        AVIF_ANIM("image/avif", true),  // AVIF 图像序列
        BMP("image/bmp", false),
    }

    fun detect(bytes: ByteArray, length: Int = bytes.size): ImageType? {
        if (length < 4) return null

        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) {
            return ImageType.JPEG
        }

        if (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        ) {
            return ImageType.PNG
        }

        if (bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() &&
            bytes[2] == 0x46.toByte() && bytes[3] == 0x38.toByte()
        ) {
            return ImageType.GIF
        }

        if (length >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) {
            // VP8X 块的标志位 0x02 表示动画
            if (length >= 21 &&
                bytes[12] == 'V'.code.toByte() && bytes[13] == 'P'.code.toByte() &&
                bytes[14] == '8'.code.toByte() && bytes[15] == 'X'.code.toByte()
            ) {
                val flags = bytes[20].toInt()
                if (flags and 0x02 != 0) return ImageType.WEBP_ANIM
            }
            return ImageType.WEBP
        }

        if (bytes[0] == 0x42.toByte() && bytes[1] == 0x4D.toByte()) {
            return ImageType.BMP
        }

        // 偏移 4 起为 "ftyp" 与品牌
        if (length >= 12 &&
            bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()
        ) {
            val brand = String(bytes, 8, 4)
            return when (brand) {
                "heic", "heix", "hevc", "hevx" -> ImageType.HEIC
                "avif" -> ImageType.AVIF
                "avis" -> ImageType.AVIF_ANIM
                // 这几个是通用品牌，兼容品牌里有 avif 的按 AVIF 处理
                "mif1", "msf1", "heim", "heis", "hevm", "hevs" ->
                    if (hasCompatibleBrand(bytes, length, "avif")) ImageType.AVIF else ImageType.HEIF
                else -> null
            }
        }

        return null
    }

    /** 兼容品牌列表从偏移 16 起，每 4 字节一项 */
    private fun hasCompatibleBrand(bytes: ByteArray, length: Int, brand: String): Boolean {
        val boxSize = ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
        val end = if (boxSize in 16..length) boxSize else length
        var offset = 16
        while (offset + 4 <= end) {
            if (bytes[offset] == brand[0].code.toByte() &&
                bytes[offset + 1] == brand[1].code.toByte() &&
                bytes[offset + 2] == brand[2].code.toByte() &&
                bytes[offset + 3] == brand[3].code.toByte()
            ) {
                return true
            }
            offset += 4
        }
        return false
    }
}
