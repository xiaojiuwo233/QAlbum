package com.xjw.qalbum.domain.model

/** 图库排列顺序，看图左右滑动也按它 */
enum class GallerySort(val label: String) {
    DATE_DESC("新到旧"),
    DATE_ASC("旧到新"),
    SIZE_DESC("大到小");

    val order: SourceSort get() = SourceSort.valueOf(name)

    companion object {
        fun fromName(name: String?): GallerySort =
            entries.firstOrNull { it.name == name } ?: DATE_DESC
    }
}
