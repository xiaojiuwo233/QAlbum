package com.xjw.qalbum.domain.model

/**
 * 看图时间线的一段：[ids] 以当前图为中心，[anchorIndex] 是它在其中的位置。
 * [total] 总数与 [rank] 序号另行查询，只用来显示「第几张」，可能有少量出入
 */
data class TimelineWindow(
    val total: Int,
    val rank: Int,
    val ids: List<Long>,
    val anchorIndex: Int,
)
