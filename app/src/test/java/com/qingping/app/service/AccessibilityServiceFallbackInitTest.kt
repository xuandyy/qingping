package com.qingping.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityServiceFallbackInitTest {

    @Test
    fun fallbackInitFiresOnceWhenOnServiceConnectedWasSkipped() {
        val gate = ServiceInitGate()
        var initCount = 0
        val fallbackFlags = mutableListOf<Boolean>()

        assertFalse(gate.isInitialized)

        val outcome = gate.ensureInitialized(fromServiceConnected = false) { isFallback ->
            initCount++
            fallbackFlags.add(isFallback)
        }

        assertEquals(ServiceInitOutcome.INITIALIZED_FROM_EVENT_FALLBACK, outcome)
        assertTrue(gate.isInitialized)
        assertEquals(1, initCount)
        assertEquals(listOf(true), fallbackFlags)
    }

    @Test
    fun subsequentEventsAndConnectDoNotReinitialize() {
        val gate = ServiceInitGate()
        var initCount = 0

        val first = gate.ensureInitialized(fromServiceConnected = false) { initCount++ }
        val second = gate.ensureInitialized(fromServiceConnected = false) { initCount++ }
        val third = gate.ensureInitialized(fromServiceConnected = true) { initCount++ }

        assertEquals(ServiceInitOutcome.INITIALIZED_FROM_EVENT_FALLBACK, first)
        assertEquals(ServiceInitOutcome.ALREADY_INITIALIZED, second)
        assertEquals(ServiceInitOutcome.ALREADY_INITIALIZED, third)
        assertEquals(1, initCount)
    }

    @Test
    fun normalOnServiceConnectedInitializesWithoutFallbackFlag() {
        val gate = ServiceInitGate()
        var initCount = 0
        var recordedFallback: Boolean? = null

        val first = gate.ensureInitialized(fromServiceConnected = true) { isFallback ->
            initCount++
            recordedFallback = isFallback
        }
        val second = gate.ensureInitialized(fromServiceConnected = false) {
            initCount++
        }

        assertEquals(ServiceInitOutcome.INITIALIZED_FROM_CONNECT, first)
        assertEquals(ServiceInitOutcome.ALREADY_INITIALIZED, second)
        assertEquals(1, initCount)
        assertEquals(false, recordedFallback)
    }

    @Test
    fun afterResetNextEventOrConnectInitializesCleanlyAgain() {
        val gate = ServiceInitGate()
        var initCount = 0
        val fallbackFlags = mutableListOf<Boolean>()

        val first = gate.ensureInitialized(fromServiceConnected = true) { isFallback ->
            initCount++
            fallbackFlags.add(isFallback)
        }
        assertEquals(ServiceInitOutcome.INITIALIZED_FROM_CONNECT, first)

        gate.reset()
        assertFalse(gate.isInitialized)

        val afterResetFallback = gate.ensureInitialized(fromServiceConnected = false) { isFallback ->
            initCount++
            fallbackFlags.add(isFallback)
        }
        assertEquals(ServiceInitOutcome.INITIALIZED_FROM_EVENT_FALLBACK, afterResetFallback)
        assertTrue(gate.isInitialized)

        gate.reset()
        assertFalse(gate.isInitialized)

        val afterSecondResetConnect = gate.ensureInitialized(fromServiceConnected = true) { isFallback ->
            initCount++
            fallbackFlags.add(isFallback)
        }
        assertEquals(ServiceInitOutcome.INITIALIZED_FROM_CONNECT, afterSecondResetConnect)
        assertEquals(3, initCount)
        assertEquals(listOf(false, true, false), fallbackFlags)
    }

    @Test
    fun failedInitializerDoesNotMarkGateInitialized() {
        val gate = ServiceInitGate()
        var attempts = 0

        try {
            gate.ensureInitialized(fromServiceConnected = false) {
                attempts++
                throw IllegalStateException("simulated init failure")
            }
        } catch (_: IllegalStateException) {
        }

        assertFalse(gate.isInitialized)
        assertEquals(1, attempts)

        val retry = gate.ensureInitialized(fromServiceConnected = false) {
            attempts++
        }
        assertEquals(ServiceInitOutcome.INITIALIZED_FROM_EVENT_FALLBACK, retry)
        assertTrue(gate.isInitialized)
        assertEquals(2, attempts)
    }
}
