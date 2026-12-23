package com.xjw.qalbum.ui.imageloading

import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import kotlin.math.max
import kotlin.math.min

/** 分块解码的坐标换算。坐标都是转正后的原图像素；方向编号同 EXIF */
internal object TileMath {
    /** 每块的边长（像素） */
    const val TILE_PX = 512

    /** 这个方向是否对调宽高 */
    fun transposes(orientation: Int): Boolean = orientation in 5..8

    /** 转正后的宽高 */
    fun orientedSize(rawWidth: Int, rawHeight: Int, orientation: Int): IntSize =
        if (transposes(orientation)) IntSize(rawHeight, rawWidth) else IntSize(rawWidth, rawHeight)

    /** [rect] 在原始像素里的范围 */
    fun toRaw(rect: IntRect, orientation: Int, rawWidth: Int, rawHeight: Int): IntRect {
        fun map(x: Int, y: Int): Pair<Int, Int> = when (orientation) {
            2 -> rawWidth - x to y
            3 -> rawWidth - x to rawHeight - y
            4 -> x to rawHeight - y
            5 -> y to x
            6 -> y to rawHeight - x
            7 -> rawWidth - y to rawHeight - x
            8 -> rawWidth - y to x
            else -> x to y
        }
        val (x1, y1) = map(rect.left, rect.top)
        val (x2, y2) = map(rect.right, rect.bottom)
        return IntRect(min(x1, x2), min(y1, y2), max(x1, x2), max(y1, y2))
    }

    /** 采样率，2 的幂，解出来不比屏幕粗 */
    fun sampleSize(screenPerImage: Float): Int {
        if (screenPerImage <= 0f || !screenPerImage.isFinite()) return 1
        val ratio = (1f / screenPerImage).toInt()
        return if (ratio <= 1) 1 else Integer.highestOneBit(ratio)
    }

    /** 一块在原图上的边长 */
    fun tileSpan(sample: Int): Int = TILE_PX * sample

    /** 一块在图上的范围 */
    fun tileRect(col: Int, row: Int, sample: Int, image: IntSize): IntRect {
        val span = tileSpan(sample)
        return IntRect(col * span, row * span, min(image.width, (col + 1) * span), min(image.height, (row + 1) * span))
    }

    /** 与 [visible] 相交的块，由近到远 */
    fun tilesCovering(visible: IntRect, sample: Int, image: IntSize): List<Pair<Int, Int>> {
        val area = visible.intersect(IntRect(0, 0, image.width, image.height))
        if (area.width <= 0 || area.height <= 0) return emptyList()
        val span = tileSpan(sample)
        val cols = (area.left / span)..((area.right - 1) / span)
        val rows = (area.top / span)..((area.bottom - 1) / span)
        val cx = (area.left + area.right) / 2f
        val cy = (area.top + area.bottom) / 2f
        return cols.flatMap { c -> rows.map { r -> c to r } }.sortedBy { (c, r) ->
            val dx = (c + 0.5f) * span - cx
            val dy = (r + 0.5f) * span - cy
            dx * dx + dy * dy
        }
    }

    /** 四边各多解 [sample] 个像素，拼接处不露缝 */
    fun withOverlap(tile: IntRect, sample: Int, image: IntSize): IntRect = IntRect(
        max(0, tile.left - sample),
        max(0, tile.top - sample),
        min(image.width, tile.right + sample),
        min(image.height, tile.bottom + sample),
    )
}
