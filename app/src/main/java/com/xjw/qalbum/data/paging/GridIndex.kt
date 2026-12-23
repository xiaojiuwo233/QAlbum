package com.xjw.qalbum.data.paging

import android.database.AbstractWindowedCursor
import android.database.Cursor
import android.database.CursorWindow
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.room.InvalidationTracker
import androidx.room.RoomDatabase
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import com.xjw.qalbum.domain.model.SourceSort
import com.xjw.qalbum.domain.model.TimelineSection
import kotlinx.coroutines.suspendCancellableCoroutine
import java.lang.ref.WeakReference

/**
 * 一个网格的有序清单：按显示顺序排好的 id，和各分组（日期或大小）的张数。条件复杂的网格（清理规则、聊天来源、回收站、
 * 归档、视频）每次刷新只查这一遍，翻页、分组标题、快速滚动条、全选都从这里取；以前这些各查各的，每翻一页还要把整个
 * 条件重算一次。
 */
class GridIndex(
    val ids: LongArray,
    /** 分组键 → 张数，按显示顺序 */
    val counts: Map<Long, Int>,
) {
    /** 一个分组的全部 id（同一组的在清单里连在一起） */
    fun idsIn(group: Long): List<Long> {
        var from = 0
        for ((key, count) in counts) {
            if (key == group) return ids.asList().subList(from, from + count)
            from += count
        }
        return emptyList()
    }
}

/**
 * [GridIndex] 的查询：[from] 是 FROM 之后的部分（表与条件），取 [id] 和排序键（按日期时是 [time]，按大小时是 [bytes]），
 * 按 [sort] 排好，同值的按 [tie]。
 */
fun gridQuery(
    from: String, args: List<Any>, sort: SourceSort, id: String, time: String, bytes: String, tie: String = id,
): SupportSQLiteQuery {
    val key = if (sort.byDate) time else bytes
    val direction = if (sort.descending) "DESC" else "ASC"
    return SimpleSQLiteQuery("SELECT $id, $key FROM $from ORDER BY $key $direction, $tie $direction", args.toTypedArray())
}

/** 执行 [gridQuery]；[groupOf] 给出一个排序键所在的分组键与范围。协程取消时中断查询 */
suspend fun RoomDatabase.gridIndex(query: SupportSQLiteQuery, groupOf: (Long) -> Pair<Long, TimelineSection>): GridIndex =
    suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        queryExecutor.execute {
            continuation.resumeWith(runCatching { query(query, signal).use { readIndex(it, groupOf) } })
        }
    }

private fun readIndex(cursor: Cursor, groupOf: (Long) -> Pair<Long, TimelineSection>): GridIndex {
    // 系统默认的游标窗口只有 2 MB（约六万行），装不下时会把整条查询从头再跑一遍；大窗口用多少才占多少内存
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) (cursor as? AbstractWindowedCursor)?.window = CursorWindow("grid", WINDOW_BYTES)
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

/**
 * 按 [GridIndex] 分页：第一次加载时查一遍清单（[index]），之后每页只按 id 取整行（[rows]，返回 id → 行）。
 * [tables] 里的表有变化就失效，下一代重新查。
 */
internal class GridPagingSource<T : Any>(
    private val db: RoomDatabase,
    private val tables: Array<String>,
    private val index: suspend () -> GridIndex,
    private val rows: suspend (List<Long>) -> Map<Long, T>,
) : PagingSource<Int, T>() {
    @Volatile private var loaded: LongArray? = null

    /** 查清单期间表又变了 */
    @Volatile private var outdated = false

    override val jumpingSupported: Boolean get() = true

    /** 刷新位置由外层的 [GatedPagingSource] 决定 */
    override fun getRefreshKey(state: PagingState<Int, T>): Int? = null

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, T> {
        val ids = loaded ?: run {
            db.invalidationTracker.addObserver(SourceObserver(tables, this, db.invalidationTracker))
            index().ids.also {
                loaded = it
                if (outdated) Handler(Looper.getMainLooper()).postDelayed(::invalidate, SETTLE_MS)
            }
        }
        val key = params.key ?: 0
        val from: Int
        val until: Int
        if (params is LoadParams.Prepend) {
            until = key.coerceAtMost(ids.size)
            from = (until - params.loadSize).coerceAtLeast(0)
        } else {
            // 刷新时原来的位置可能已经超出末尾（刚删了一批）：停在最后一页
            from = if (key < ids.size) key else (ids.size - params.loadSize).coerceAtLeast(0)
            until = (from + params.loadSize).coerceAtMost(ids.size)
        }
        val page = ids.asList().subList(from, until)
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

    /** 清单还没查完时先不作废：写得勤时（批量删除、扫描）每次都从头查，页面就一直出不来。查完显示出来再刷新 */
    private fun onChanged() {
        outdated = true
        if (loaded != null) invalidate()
    }

    /** 失效通知只弱引用分页源：页面关掉后不占着整份清单，下次有变化时顺手注销 */
    private class SourceObserver(tables: Array<String>, source: GridPagingSource<*>, private val tracker: InvalidationTracker) :
        InvalidationTracker.Observer(tables) {
        private val source = WeakReference(source)

        override fun onInvalidated(tables: Set<String>) {
            val current = source.get()
            if (current == null || current.invalid) tracker.removeObserver(this) else current.onChanged()
        }
    }

    private companion object {
        /** 查清单期间表变了的，显示出来多久后再刷新 */
        const val SETTLE_MS = 300L
    }
}
