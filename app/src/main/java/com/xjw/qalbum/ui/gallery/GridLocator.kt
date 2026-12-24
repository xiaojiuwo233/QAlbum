package com.xjw.qalbum.ui.gallery

import androidx.paging.PagingData
import com.xjw.qalbum.domain.model.SourceSort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** 按时间定位一张图，之后可以回到原来的排序与位置。[setSort] 保存页面的排序 */
class GridLocator internal constructor(
    private val grid: IndexedGrid,
    private val scope: CoroutineScope,
    private val setSort: suspend (SourceSort) -> Unit,
) {
    val located: StateFlow<Located?> = grid.located.stateIn(scope, SharingStarted.Eagerly, null)

    val canReturn: StateFlow<Boolean> = grid.canReturn.stateIn(scope, SharingStarted.Eagerly, false)

    /** 这时换排序不回到顶部 */
    fun isActive(): Boolean = grid.locating

    fun locate(id: Long) {
        grid.locate(id)
        scope.launch { setSort(SourceSort.DATE_DESC) }
    }

    /** 网格 [pages] 不在屏幕上时用，加载好后返回 */
    suspend fun locateIn(pages: Flow<PagingData<GalleryTimelineItem>>, id: Long) {
        grid.locate(id)
        setSort(SourceSort.DATE_DESC)
        grid.awaitLocated(pages)
    }

    fun goBack() {
        val sort = grid.goBack() ?: return
        scope.launch { setSort(sort) }
    }

    /** 不再提示返回 */
    fun stay() = grid.forgetOrigin()
}
