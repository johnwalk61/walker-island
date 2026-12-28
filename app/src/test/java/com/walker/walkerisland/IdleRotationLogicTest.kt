package com.walker.walkerisland

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IdleRotationLogicTest {

    @Test
    fun advancesToNextAvailableAndWraps() {
        val available = listOf("clock", "date", "battery")
        assertEquals("date", IdleRotationLogic.nextKind(available, "clock"))
        assertEquals("battery", IdleRotationLogic.nextKind(available, "date"))
        assertEquals("clock", IdleRotationLogic.nextKind(available, "battery"))
    }

    @Test
    fun skipsUnavailableKinds() {
        val available = listOf("clock", "weather")
        assertEquals("weather", IdleRotationLogic.nextKind(available, "clock"))
        assertEquals("clock", IdleRotationLogic.nextKind(available, "weather"))
    }

    @Test
    fun removedCurrentLandsOnTheNextAvailable() {
        val available = listOf("clock", "date")
        assertEquals("clock", IdleRotationLogic.nextKind(available, "battery"))
    }

    @Test
    fun nullCurrentStartsAtFirstAvailable() {
        assertEquals("date", IdleRotationLogic.nextKind(listOf("date", "weather"), null))
    }

    @Test
    fun emptyAvailableHasNoNext() {
        assertNull(IdleRotationLogic.nextKind(emptyList(), "clock"))
        assertNull(IdleRotationLogic.nextKind(emptyList(), null))
    }
}
