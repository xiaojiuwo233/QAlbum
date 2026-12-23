package com.xjw.qalbum.ui.imageloading

import android.util.LruCache
import coil3.memory.MemoryCache

/** 格子里小图的缓存键，看图页用它作占位图，打开动画一开始就有图 */
object TileImageKeys {
    private val keys = LruCache<Long, MemoryCache.Key>(512)

    fun put(imageId: Long, key: MemoryCache.Key) {
        keys.put(imageId, key)
    }

    operator fun get(imageId: Long): MemoryCache.Key? = keys.get(imageId)
}
