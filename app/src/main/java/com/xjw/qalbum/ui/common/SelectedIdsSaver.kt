package com.xjw.qalbum.ui.common

import androidx.compose.runtime.saveable.listSaver

/**
 * 多选的图片 id 存进界面状态，与弹窗开关成对恢复。选得太多时不存：切到后台时系统一次最多收约 1 MB，
 * 全选几万张会直接崩溃；只有进程被系统回收后再打开时才会少了这份选择。
 */
internal val SelectedIdsSaver = listSaver<Set<Long>, Long>(
    save = { ids -> if (ids.size <= MAX_SAVED_IDS) ids.toList() else emptyList() },
    restore = { it.toSet() },
)

private const val MAX_SAVED_IDS = 5_000
