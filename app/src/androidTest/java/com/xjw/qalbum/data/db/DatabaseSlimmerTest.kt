package com.xjw.qalbum.data.db

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xjw.qalbum.TestDatabase
import com.xjw.qalbum.addOrigins
import com.xjw.qalbum.appContext
import com.xjw.qalbum.exec
import com.xjw.qalbum.long
import com.xjw.qalbum.md5
import com.xjw.qalbum.qqOrigin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 精简数据库：大批删除中途停下留下的空页还给系统，文件变小，之后切回自动回收 */
@RunWith(AndroidJUnit4::class)
class DatabaseSlimmerTest {
    private val dbName = "slimmer-test.db"
    /** 要看文件大小，建在磁盘上 */
    @get:Rule val database = TestDatabase(dbName)
    private val db get() = database.db

    @Test
    fun freePagesGoBackToTheSystem() = runBlocking {
        (1..3_000).map { qqOrigin("o$it", md5(it), "g${it % 7}", "s${it % 13}", 1_000L + it) }
            .chunked(500).forEach { db.addOrigins(*it.toTypedArray()) }
        // 停在增量回收（大批删除中途停下时的样子）：删出来的空页留在文件里
        db.withTransaction { db.query("PRAGMA auto_vacuum = 2", null).use { it.moveToFirst() } }
        db.exec("DELETE FROM qq_origins")

        val slimmer = DatabaseSlimmer(appContext, db, dbName)
        val before = slimmer.usage()
        assertTrue(before.freeBytes > 0)
        val phases = mutableListOf<String>()
        val saved = slimmer.slim { label, _, _ -> phases += label }

        assertEquals(listOf("释放空间"), phases)
        assertTrue("saved=$saved", saved > 0)
        assertEquals(0L, db.long("PRAGMA freelist_count"))
        assertEquals(1L, db.long("PRAGMA auto_vacuum"))
        assertTrue(slimmer.usage().totalBytes < before.totalBytes)
        // 没什么可精简时什么也不做
        assertEquals(0L, slimmer.slim { _, _, _ -> })
    }
}
