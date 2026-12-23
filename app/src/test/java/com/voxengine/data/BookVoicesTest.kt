package com.voxengine.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BookVoicesTest {
    @Test fun manualAndAssignedMembershipsAreIndependentAcrossBooks() {
        val first = BookVoices(setOf(1), setOf("苏打"))
        val second = BookVoices(setOf(2), emptySet())
        val assigned = VoiceListItem(2, "苏打", "design", "", "", "mimo", null, null, null)
        val manual = assigned.copy(id = 1, name = "冰糖")
        assertTrue(first.contains(assigned))
        assertTrue(second.contains(assigned))
        assertTrue(first.contains(manual))
        assertFalse(second.contains(manual))
        assertFalse(first.contains(assigned.copy(id = 3, name = "白桦")))
    }
}
