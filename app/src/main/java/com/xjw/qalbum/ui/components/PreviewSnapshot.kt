package com.xjw.qalbum.ui.components

import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.xjw.qalbum.ui.gallery.GalleryTimelineItem.Photo

/** 看图清单：点开时网格里的全部图片，页码与总数按它算，内容翻到附近时由 [load] 读取。打开期间网格的变化不影响它 */
@Stable
internal class PreviewSnapshot(ids: LongArray, opened: Photo, private val load: suspend (List<Long>) -> Map<Long, Photo>) {
    /** 各页的 id，合并显示时是代表图 */
    var ids: LongArray by mutableStateOf(ids)
        private set

    /** 点开的那张所在的页，不在清单里为 -1 */
    val start: Int = ids.indexOf(opened.image.id)

    private val photos = mutableStateMapOf(opened.image.id to opened)

    /** 每次更新加一，其他版本据此重新获取 */
    var revision by mutableIntStateOf(0)
        private set

    /** 还没读到时为 null */
    operator fun get(page: Int): Photo? = ids.getOrNull(page)?.let(photos::get)

    suspend fun loadAround(page: Int) {
        val near = ids.slice((page - NEARBY).coerceAtLeast(0)..(page + NEARBY).coerceAtMost(ids.lastIndex))
        val missing = near.filter { it !in photos }
        if (missing.isNotEmpty()) photos.putAll(load(missing))
    }

    /** 操作后更新：[changes] 是这些图现在的样子，null 为不再列出 */
    fun update(changes: Map<Long, Photo?>) {
        for ((id, photo) in changes) {
            photos -= id
            if (photo != null) photos[photo.image.id] = photo
            val page = ids.indexOf(id)
            if (page < 0 || photo?.image?.id == id) continue
            val now = if (photo == null) longArrayOf() else longArrayOf(photo.image.id)
            ids = ids.copyOfRange(0, page) + now + ids.copyOfRange(page + 1, ids.size)
        }
        revision++
    }

    /** 操作后重新读取 [changed]，读不到的不再列出 */
    suspend fun reload(changed: Collection<Long>) {
        val now = load(changed.toList())
        update(changed.associateWith { now[it] })
    }

    private companion object {
        /** 前后各读这么多页 */
        const val NEARBY = 20
    }
}

/** 翻看 [snapshot] 的 pager，翻到哪里就读取附近的内容 */
@Composable
internal fun rememberPreviewPager(snapshot: PreviewSnapshot): PagerState {
    val pager = rememberPagerState(snapshot.start) { snapshot.ids.size }
    LaunchedEffect(snapshot) {
        snapshotFlow { pager.currentPage to snapshot.ids }.collect { (page) -> snapshot.loadAround(page) }
    }
    return pager
}
