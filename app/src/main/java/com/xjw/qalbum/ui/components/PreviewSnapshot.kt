package com.xjw.qalbum.ui.components

import androidx.paging.compose.LazyPagingItems
import com.xjw.qalbum.ui.gallery.GalleryTimelineItem

/** 看图快照：打开时网格里已加载的内容，[start] 是点开的那张 */
internal data class PreviewSnapshot<T>(val items: List<T>, val start: Int) {
    /** 操作后换成 [items]，没有了为 null */
    fun with(items: List<T>): PreviewSnapshot<T>? = if (items.isEmpty()) null else copy(items = items)
}

/** 点开 [id] 时的快照 */
internal fun <T> LazyPagingItems<GalleryTimelineItem>.previewAt(id: Long, transform: (GalleryTimelineItem.Photo) -> T): PreviewSnapshot<T>? {
    val loaded = itemSnapshotList.items.filterIsInstance<GalleryTimelineItem.Photo>()
    val index = loaded.indexOfFirst { it.image.id == id }
    return if (index < 0) null else PreviewSnapshot(loaded.map(transform), index)
}
