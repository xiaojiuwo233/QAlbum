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

/**
 * 网格的有序清单：按显示顺序排好的 id 与各分组的张数。每次刷新只查一遍，翻页、分组标题、快速滚动与全选都从这里取。
 * 网格里每组图片前面有一个标题，标题也占一个位置
 */
class GridIndex(
    val ids: LongArray,
    /** 分组键与张数，按显示顺序 */
    val counts: Map<Long, Int>,
) {
    private val groups = counts.keys.toLongArray()

    /** 各分组的第一张在 [ids] 里的位置，最后多一个总数 */
    private val starts = counts.values.runningFold(0, Int::plus).toIntArray()

    /** 各分组的标题在网格里的位置 */
    private val headers = IntArray(groups.size) { starts[it] + it }

    /** 网格的项数，包括标题 */
    val size: Int get() = ids.size + groups.size

    /** 网格第 [position] 项是哪个分组的标题，是图片时为 null */
    fun headerAt(position: Int): Long? = groups.getOrNull(headers.binarySearch(position))

    /** 网格第 [position] 项的图片，标题对应这组的第一张 */
    fun idAt(position: Int): Long {
        val header = headers.binarySearch(position)
        // 找不到时返回 -(前面的标题数) - 1
        return ids[if (header >= 0) starts[header] else position + header + 1]
    }

    /** 图片 [id] 在网格里的位置，不在时为 -1 */
    fun positionOf(id: Long): Int {
        val at = ids.indexOf(id)
        if (at < 0) return -1
        // 不是一组的第一张时返回 -(所在的分组) - 2
        val group = starts.binarySearch(at).let { if (it >= 0) it else -it - 2 }
        return at + group + 1
    }

    /** 一个分组的全部 id，在清单里是连着的 */
    fun idsIn(group: Long): List<Long> {
        val at = groups.indexOf(group)
        return if (at < 0) emptyList() else ids.asList().subList(starts[at], starts[at + 1])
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

/** 按 [GridIndex] 分页：第一次加载时取清单（[index]），从 [start] 开始，之后按位置取每一页（[page]） */
internal class GridPagingSource<T : Any>(
    private val index: suspend () -> GridIndex,
    private val page: suspend (index: GridIndex, positions: IntRange) -> List<T>,
    private val start: (GridIndex) -> Int = { 0 },
) : PagingSource<Int, T>() {
    private var loaded: GridIndex? = null

    override val jumpingSupported: Boolean get() = true

    /** 刷新后停在原来的位置 */
    override fun getRefreshKey(state: PagingState<Int, T>): Int? =
        state.anchorPosition?.let { maxOf(0, it - state.config.initialLoadSize / 2) }

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, T> {
        val index = loaded ?: index().also { loaded = it }
        val size = index.size
        val key = params.key ?: start(index)
        val from: Int
        val until: Int
        if (params is LoadParams.Prepend) {
            until = key.coerceAtMost(size)
            from = (until - params.loadSize).coerceAtLeast(0)
        } else {
            // 原来的位置可能已超出末尾（刚删了一批），停在最后一页
            from = if (key < size) key else (size - params.loadSize).coerceAtLeast(0)
            until = (from + params.loadSize).coerceAtMost(size)
        }
        val data = page(index, from until until)
        if (invalid) return LoadResult.Invalid()
        return LoadResult.Page(
            data = data,
            prevKey = from.takeIf { it > 0 },
            nextKey = until.takeIf { it < size },
            itemsBefore = from,
            itemsAfter = size - until,
        )
    }
}
