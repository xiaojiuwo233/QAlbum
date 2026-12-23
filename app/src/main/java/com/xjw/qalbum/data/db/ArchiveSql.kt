package com.xjw.qalbum.data.db

import androidx.sqlite.db.SupportSQLiteQuery
import com.xjw.qalbum.data.paging.gridQuery
import com.xjw.qalbum.domain.model.SourceSort

/** 图库的查询。active 的图都不是缩略图，不必再判断类型 */
object TimelineSql {
    /** [stacked] 为合并显示：每张图只留代表图，大小按整组合计 */
    fun index(sort: SourceSort, stacked: Boolean): SupportSQLiteQuery = gridQuery(
        "images i WHERE i.status = 'active'" + if (stacked) " AND i.variant_hidden = 0" else "",
        emptyList(), sort, id = "i.id", time = "i.mtime", bytes = if (stacked) "i.variant_bytes" else "i.size",
    )
}

/** 归档页的查询 */
object ArchiveSql {
    /** 归档的图，每张只取一个版本，优先取最大的非缩略图。[statuses] 见 ArchiveManager.statusesOf */
    fun index(statuses: List<String>, sort: SourceSort): SupportSQLiteQuery {
        val states = statuses.joinToString(",") { "?" }
        return gridQuery(
            """images i WHERE i.is_protected = 1 AND i.status IN ($states)
                AND (i.variant_group IS NULL OR i.id = (SELECT f.id FROM images f WHERE f.variant_group = i.variant_group
                    AND f.is_protected = 1 AND f.status IN ($states) ORDER BY f.source_type = 'chatthumb', f.size DESC, f.id LIMIT 1))""",
            statuses + statuses, sort, id = "i.id", time = "i.mtime", bytes = "i.size",
        )
    }
}
