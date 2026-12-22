package com.xjw.qalbum.ui.common

import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SelectedIdsSaverTest {
    private fun save(ids: Set<Long>): Any? = with(SelectedIdsSaver) { SaverScope { true }.save(ids) }

    @Test
    fun `选得不多时原样恢复，成千上万张时不存`() {
        val few = (1L..5_000L).toSet()
        assertEquals(few, SelectedIdsSaver.restore(save(few)!!))
        assertNull(save((1L..5_001L).toSet()))
    }
}
