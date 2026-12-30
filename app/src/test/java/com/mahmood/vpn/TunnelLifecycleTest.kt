package com.mahmood.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelLifecycleTest {
    @Test
    fun openingActivityWithoutConnectionIntentNeverArmsRecovery() {
        val lifecycle = TunnelLifecycle()

        assertTrue(lifecycle.observeBackendState(false))
        assertFalse(lifecycle.canAttemptRecovery())
        assertEquals(TunnelPhase.IDLE, lifecycle.snapshot().phase)
    }

    @Test
    fun unexpectedDownAfterEstablishedUserConnectionArmsOneRecovery() {
        val lifecycle = TunnelLifecycle()
        val start = lifecycle.beginUserConnect()
        assertNotNull(start)
        lifecycle.completeConnect(start!!)

        assertTrue(lifecycle.observeBackendState(false))
        assertEquals(TunnelPhase.DISCONNECTED, lifecycle.snapshot().phase)
        assertTrue(lifecycle.canAttemptRecovery())
    }

    @Test
    fun transientDownDuringStartDoesNotEraseStartingState() {
        val lifecycle = TunnelLifecycle()
        val start = lifecycle.beginUserConnect()!!

        assertFalse(lifecycle.observeBackendState(false))
        assertEquals(TunnelPhase.STARTING, lifecycle.snapshot().phase)
        assertFalse(lifecycle.canAttemptRecovery())

        lifecycle.completeConnect(start)
        assertEquals(TunnelPhase.CONNECTED, lifecycle.snapshot().phase)
    }

    @Test
    fun recoveryAttemptIsSingleFlight() {
        val lifecycle = connectedLifecycle()
        lifecycle.observeBackendState(false)

        val recovery = lifecycle.beginRecoveryConnect()
        assertNotNull(recovery)
        assertEquals(TunnelPhase.RECONNECTING, lifecycle.snapshot().phase)
        assertNull(lifecycle.beginRecoveryConnect())

        lifecycle.completeConnect(recovery!!)
        assertEquals(TunnelPhase.CONNECTED, lifecycle.snapshot().phase)
        assertFalse(lifecycle.canAttemptRecovery())
    }

    @Test
    fun failedStartClearsAutomaticReconnectIntent() {
        val lifecycle = TunnelLifecycle()
        val start = lifecycle.beginUserConnect()!!

        lifecycle.failConnect(start, backendStillUp = false)

        assertEquals(TunnelPhase.FAILED, lifecycle.snapshot().phase)
        assertFalse(lifecycle.snapshot().connectionDesired)
        assertFalse(lifecycle.canAttemptRecovery())
    }

    @Test
    fun failedStartPreservesActuallyActiveBackendState() {
        val lifecycle = TunnelLifecycle()
        val start = lifecycle.beginUserConnect()!!

        lifecycle.failConnect(start, backendStillUp = true)

        assertEquals(TunnelPhase.CONNECTED, lifecycle.snapshot().phase)
        assertTrue(lifecycle.snapshot().connectionDesired)
        assertFalse(lifecycle.canAttemptRecovery())
    }

    @Test
    fun manualDisconnectDisarmsRecoveryBeforeBackendGoesDown() {
        val lifecycle = connectedLifecycle()
        val stop = lifecycle.beginManualDisconnect()
        assertNotNull(stop)

        assertEquals(TunnelPhase.STOPPING, lifecycle.snapshot().phase)
        assertTrue(lifecycle.observeBackendState(false))
        lifecycle.completeDisconnect(stop!!)

        assertEquals(TunnelPhase.IDLE, lifecycle.snapshot().phase)
        assertFalse(lifecycle.snapshot().connectionDesired)
        assertFalse(lifecycle.canAttemptRecovery())
    }

    @Test
    fun failedManualDisconnectDoesNotArmRecovery() {
        val lifecycle = connectedLifecycle()
        val stop = lifecycle.beginManualDisconnect()!!

        lifecycle.failDisconnect(stop, backendStillUp = false)

        assertEquals(TunnelPhase.DISCONNECTED, lifecycle.snapshot().phase)
        assertFalse(lifecycle.snapshot().connectionDesired)
        assertFalse(lifecycle.canAttemptRecovery())
    }

    @Test
    fun recoveryCannotStartAfterManualIntentIsCleared() {
        val lifecycle = connectedLifecycle()
        lifecycle.observeBackendState(false)
        assertTrue(lifecycle.canAttemptRecovery())

        // A manual connect request replaces the recovery intent and becomes a
        // normal user-start operation, not a second automatic recovery.
        val manualStart = lifecycle.beginUserConnect()
        assertNotNull(manualStart)
        assertFalse(lifecycle.canAttemptRecovery())
        assertEquals(TunnelPhase.STARTING, lifecycle.snapshot().phase)
    }

    @Test
    fun staleOperationCannotCompleteAfterANewerGeneration() {
        val lifecycle = connectedLifecycle()
        val oldGeneration = lifecycle.snapshot().generation
        lifecycle.observeBackendState(false)
        val recovery = lifecycle.beginRecoveryConnect()!!

        lifecycle.failConnect(oldGeneration, backendStillUp = false)

        assertEquals(TunnelPhase.RECONNECTING, lifecycle.snapshot().phase)
        lifecycle.completeConnect(recovery)
        assertEquals(TunnelPhase.CONNECTED, lifecycle.snapshot().phase)
    }

    @Test
    fun duplicateUserConnectIsRejectedWhileConnectedOrStarting() {
        val lifecycle = TunnelLifecycle()
        val first = lifecycle.beginUserConnect()
        assertNotNull(first)
        assertNull(lifecycle.beginUserConnect())

        lifecycle.completeConnect(first!!)
        assertNull(lifecycle.beginUserConnect())
    }

    private fun connectedLifecycle(): TunnelLifecycle {
        val lifecycle = TunnelLifecycle()
        val start = lifecycle.beginUserConnect()!!
        lifecycle.completeConnect(start)
        return lifecycle
    }
    @Test
    fun failedRecoveryAttemptsAreBoundedToThree() {
        val lifecycle = connectedLifecycle()
        lifecycle.observeBackendState(false)

        repeat(3) { index ->
            val operation = lifecycle.beginRecoveryConnect()
            assertNotNull(operation)
            lifecycle.failConnect(operation!!, backendStillUp = false, wasRecoveryAttempt = true)

            val expectedAttempts = index + 1
            assertEquals(expectedAttempts, lifecycle.snapshot().recoveryAttempts)
            assertEquals(expectedAttempts < 3, lifecycle.canAttemptRecovery())
        }

        assertEquals(TunnelPhase.FAILED, lifecycle.snapshot().phase)
        assertFalse(lifecycle.snapshot().connectionDesired)
        assertFalse(lifecycle.canAttemptRecovery())
    }

    @Test
    fun duplicateDownEventDoesNotResetRecoveryBudget() {
        val lifecycle = connectedLifecycle()
        lifecycle.observeBackendState(false)

        val first = lifecycle.beginRecoveryConnect()!!
        lifecycle.failConnect(first, backendStillUp = false, wasRecoveryAttempt = true)
        assertEquals(1, lifecycle.snapshot().recoveryAttempts)

        lifecycle.observeBackendState(false)

        assertEquals(1, lifecycle.snapshot().recoveryAttempts)
        assertTrue(lifecycle.canAttemptRecovery())
    }

}
