package com.xjw.qalbum.data.paging

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 批量操作与批量写入期间不逐批刷新 */
class RefreshGateTest {

    @Test
    fun `重叠的操作全部结束后才放行`() = runBlocking {
        val gate = RefreshGate()
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        val operations = listOf(first, second).map { launch { gate.hold { it.await() } } }
        yield()
        val waiting = async { gate.awaitOpen() }
        first.complete(Unit)
        operations[0].join()
        assertTrue(gate.held)
        assertFalse(waiting.isCompleted)
        second.complete(Unit)
        waiting.await()
        assertFalse(gate.held)
    }

    @Test
    fun `批量写入期间发出一个结果后等写入结束再取下一个`() = runBlocking {
        val written = CompletableDeferred<Unit>()
        val writing = launch { BulkWrites.hold { written.await() } }
        yield()
        var queries = 0
        val results = async { flow { repeat(3) { emit(++queries) } }.calmDuringBulkWrites().toList() }
        yield()
        assertEquals(1, queries)
        written.complete(Unit)
        assertEquals(listOf(1, 2, 3), results.await())
        writing.join()
    }
}
