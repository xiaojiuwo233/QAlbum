package com.xjw.qalbum.ui.detail

import com.xjw.qalbum.data.db.entity.ImageEntity

/** 刚从网格点开的图。看图页第一帧就用它显示，不等数据库，共享元素转场才有终点 */
object OpeningImage {
    @Volatile
    private var image: ImageEntity? = null

    fun set(image: ImageEntity) {
        this.image = image
    }

    fun peek(id: Long): ImageEntity? = image?.takeIf { it.id == id }
}
