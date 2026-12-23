package com.xjw.qalbum.data.paging

import android.database.AbstractWindowedCursor
import android.database.Cursor
import android.database.CursorWindow
import android.os.Build
import android.os.CancellationSignal
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.room.RoomDatabase
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import com.xjw.qalbum.domain.model.SourceSort
import com.xjw.qalbum.domain.model.TimelineSection
import kotlinx.coroutines.suspendCancellableCoroutine

/** 网格的有序清单：按显示顺序排好的 id 与各分组的张数。每次刷新只查一遍，翻页、分组标题、快速滚动与全选都从这里取 */
class GridIndex(
    val ids: LongArray,
    /** 分组键与张数，按显示顺序 */
    val counts: Map<Long, Int>,
) {
    /** 一个分组的全部 id，在清单里是连着的 */
    fun idsIn(group: Long): List<Long> {
        var from = 0
        for ((key, count) in counts) {
            if (key == group) return ids.asList().subList(from, from + count)
            from += count
        }
        return emptyList()
    }
}

/** [GridIndex] 的查询：[from] 是 FROM 之后的部分；按 [sort] 用 [time] 或 [bytes] 排序，同值的按 [tie] */
fun gridQuery(
    from: String, args: List<Any>, sort: SourceSort, id: String, time: String, bytes: String, tie: String = id,
): SupportSQLiteQuery {
    val key = if (sort.byDate) time else bytes
    val direction = if (sort.descending) "DESC" else "ASC"
    return SimpleSQLiteQuery("SELECT $id, $key FROM $from ORDER BY $key $direction, $tie $direction", args.toTypedArray())
}

/** 执行 [gridQuery]；[groupOf] 给出排序键所在的分组与范围 */
suspend fun RoomDatabase.gridIndex(query: SupportSQLiteQuery, groupOf: (Long) -> Pair<Long, TimelineSection>): GridIndex =
    read(query) { readIndex(it, groupOf) }

/** 查询结果第一列的全部 id */
suspend fun RoomDatabase.ids(query: SupportSQLiteQuery): List<Long> =
    read(query) { cursor -> LongArray(cursor.count) { cursor.moveToPosition(it); cursor.getLong(0) }.asList() }

private suspend fun <T> RoomDatabase.read(query: SupportSQLiteQuery, block: (Cursor) -> T): T = suspendCancellableCoroutine { continuation ->
    val signal = CancellationSignal()
    continuation.invokeOnCancellation { signal.cancel() }
    queryExecutor.execute {
        continuation.resumeWith(runCatching {
            query(query, signal).use { cursor ->
                // 默认的游标窗口只有 2 MB（约六万行），装不下时会从头再查一遍
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) (cursor as? AbstractWindowedCursor)?.window = CursorWindow("ids", WINDOW_BYTES)
                block(cursor)
            }
        })
    }
}

private fun readIndex(cursor: Cursor, groupOf: (Long) -> Pair<Long, TimelineSection>): GridIndex {
    val ids = LongArray(cursor.count)
    val counts = LinkedHashMap<Long, Int>()
    var group = 0L
    var section: TimelineSection? = null
    var start = 0
    while (cursor.moveToNext()) {
        val row = cursor.position
        val value = cursor.getLong(1)
        ids[row] = cursor.getLong(0)
        if (section != null && value in section) continue
        if (section != null) counts[group] = row - start
        groupOf(value).let { (key, range) -> group = key; section = range }
        start = row
    }
    if (section != null) counts[group] = ids.size - start
    return GridIndex(ids, counts)
}

private const val WINDOW_BYTES = 32L * 1024 * 1024

/** 按 [GridIndex] 分页：第一次加载时取清单（[index]），之后每页按 id 取整行（[rows]） */
internal class GridPagingSource<T : Any>(
    private val index: suspend () -> GridIndex,
    private val rows: suspend (List<Long>) -> Map<Long, T>,
) : PagingSource<Int, T>() {
    private var ids: List<Long>? = null

    override val jumpingSupported: Boolean get() = true

    /** 刷新后停在原来的位置 */
    override fun getRefreshKey(state: PagingState<Int, T>): Int? =
        state.anchorPosition?.let { maxOf(0, it - state.config.initialLoadSize / 2) }

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, T> {
        val ids = ids ?: index().ids.asList().also { ids = it }
        val key = params.key ?: 0
        val from: Int
        val until: Int
        if (params is LoadParams.Prepend) {
            until = key.coerceAtMost(ids.size)
            from = (until - params.loadSize).coerceAtLeast(0)
        } else {
            // 原来的位置可能已超出末尾（刚删了一批），停在最后一页
            from = if (key < ids.size) key else (ids.size - params.loadSize).coerceAtLeast(0)
            until = (from + params.loadSize).coerceAtMost(ids.size)
        }
        val page = ids.subList(from, until)
        val found = rows(page)
        if (invalid) return LoadResult.Invalid()
        return LoadResult.Page(
            data = page.mapNotNull(found::get),
            prevKey = from.takeIf { it > 0 },
            nextKey = until.takeIf { it < ids.size },
            itemsBefore = from,
            itemsAfter = ids.size - until,
        )
    }
}
