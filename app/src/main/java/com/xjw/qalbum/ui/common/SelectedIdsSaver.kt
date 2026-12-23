package com.xjw.qalbum.ui.common

import androidx.compose.runtime.saveable.listSaver

/** 保存多选的图片。选得太多时不保存：系统一次最多收约 1 MB，超过会崩溃 */
internal val SelectedIdsSaver = listSaver<Set<Long>, Long>(
    save = { ids -> if (ids.size <= MAX_SAVED_IDS) ids.toList() else emptyList() },
    restore = { it.toSet() },
)

private const val MAX_SAVED_IDS = 5_000
