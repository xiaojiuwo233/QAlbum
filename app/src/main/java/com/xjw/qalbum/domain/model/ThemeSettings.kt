package com.xjw.qalbum.domain.model

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** 由主题色生成配色的风格 */
enum class PaletteStyle { VIBRANT, TONAL_SPOT, EXPRESSIVE, FIDELITY }

/** 外观设置。[dynamicColor] 跟随壁纸（Android 12 起），否则用 [seedColor] 按 [style] 生成；[pureBlack] 深色背景为纯黑 */
data class ThemeSettings(
    val mode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    val seedColor: Int = DEFAULT_SEED_COLOR,
    val style: PaletteStyle = PaletteStyle.VIBRANT,
    val pureBlack: Boolean = false,
) {
    companion object {
        /** 默认的主题色 */
        const val DEFAULT_SEED_COLOR: Int = 0xFF1565C0.toInt()
    }
}
