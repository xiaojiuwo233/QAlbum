package com.xjw.qalbum.data.paging

import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.xjw.qalbum.data.db.dao.ImageDao

/** 先取一页 id，再按 id 读整行（[rows]）。Room 会把查询包起来数总数，查询只取 id 时数总数只读索引 */
internal class IdPagingSource<T : Any>(
    private val ids: PagingSource<Int, ImageDao.IdRow>,
    private val rows: suspend (List<Long>) -> Map<Long, T>,
) : PagingSource<Int, T>() {

    init {
        ids.registerInvalidatedCallback(::invalidate)
        registerInvalidatedCallback(ids::invalidate)
    }

    /** 刷新位置由外层的 [GatedPagingSource] 决定 */
    override fun getRefreshKey(state: PagingState<Int, T>): Int? = null

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, T> = when (val page = ids.load(params)) {
        is LoadResult.Page -> {
            val ids = page.data.map { it.id }
            LoadResult.Page(rows(ids).let { found -> ids.mapNotNull(found::get) }, page.prevKey, page.nextKey, page.itemsBefore, page.itemsAfter)
        }
        is LoadResult.Error -> LoadResult.Error(page.throwable)
        is LoadResult.Invalid -> LoadResult.Invalid()
    }
}
