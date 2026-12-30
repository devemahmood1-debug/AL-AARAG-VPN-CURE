package com.mahmood.vpn

/**
 * Process-local state machine for the WireGuard tunnel lifecycle.
 *
 * A reconnect is permitted only after an established, user-requested connection
 * unexpectedly transitions to DOWN. Merely opening the Activity or observing a
 * network becoming available never creates a connection intent.
 */
internal enum class TunnelPhase {
    IDLE,
    STARTING,
    CONNECTED,
    STOPPING,
    DISCONNECTED,
    RECONNECTING,
    FAILED
}

internal data class TunnelLifecycleSnapshot(
    val phase: TunnelPhase,
    val connectionDesired: Boolean,
    val recoveryPending: Boolean,
    val generation: Long,
    val recoveryAttempts: Int
)

internal class TunnelLifecycle {
    private companion object {
        const val MAX_RECOVERY_ATTEMPTS = 3
    }

    private var phase = TunnelPhase.IDLE
    private var connectionDesired = false
    private var recoveryPending = false
    private var generation = 0L
    private var recoveryAttempts = 0

    @Synchronized
    fun beginUserConnect(): Long? {
        if (phase in setOf(
                TunnelPhase.STARTING,
                TunnelPhase.CONNECTED,
                TunnelPhase.STOPPING,
                TunnelPhase.RECONNECTING
            )
        ) return null

        generation += 1
        connectionDesired = true
        recoveryPending = false
        recoveryAttempts = 0
        phase = TunnelPhase.STARTING
        return generation
    }

    @Synchronized
    fun beginRecoveryConnect(): Long? {
        if (!canAttemptRecoveryLocked()) return null

        generation += 1
        recoveryAttempts += 1
        recoveryPending = false
        phase = TunnelPhase.RECONNECTING
        return generation
    }

    /**
     * Returns false for stale DOWN/UP callbacks that belong to an in-flight
     * start or stop operation. Callers must not overwrite runtime state for
     * an event rejected here.
     */
    @Synchronized
    fun observeBackendState(isUp: Boolean): Boolean {
        if (isUp) {
            if (phase == TunnelPhase.STOPPING) return false
            phase = TunnelPhase.CONNECTED
            recoveryPending = false
            recoveryAttempts = 0
            return true
        }

        return when (phase) {
            TunnelPhase.STARTING,
            TunnelPhase.RECONNECTING -> false

            TunnelPhase.STOPPING,
            TunnelPhase.IDLE -> true

            TunnelPhase.CONNECTED -> {
                recoveryPending = connectionDesired
                recoveryAttempts = 0
                phase = TunnelPhase.DISCONNECTED
                true
            }

            TunnelPhase.DISCONNECTED,
            TunnelPhase.FAILED -> {
                // Repeated DOWN callbacks must not reset the bounded retry budget.
                recoveryPending = connectionDesired && recoveryAttempts < MAX_RECOVERY_ATTEMPTS
                true
            }
        }
    }

    @Synchronized
    fun completeConnect(operation: Long) {
        if (operation != generation) return
        if (phase == TunnelPhase.STARTING ||
            phase == TunnelPhase.RECONNECTING ||
            phase == TunnelPhase.CONNECTED
        ) {
            phase = TunnelPhase.CONNECTED
            recoveryPending = false
            recoveryAttempts = 0
        }
    }

    @Synchronized
    fun failConnect(
        operation: Long,
        backendStillUp: Boolean,
        wasRecoveryAttempt: Boolean = false
    ) {
        if (operation != generation) return

        if (backendStillUp) {
            phase = TunnelPhase.CONNECTED
            connectionDesired = true
            recoveryPending = false
            recoveryAttempts = 0
        } else if (wasRecoveryAttempt && recoveryAttempts < MAX_RECOVERY_ATTEMPTS) {
            // Keep the original user intent for a small, bounded retry window.
            phase = TunnelPhase.DISCONNECTED
            connectionDesired = true
            recoveryPending = true
        } else {
            phase = TunnelPhase.FAILED
            connectionDesired = false
            recoveryPending = false
        }
    }

    @Synchronized
    fun beginManualDisconnect(): Long? {
        if (phase != TunnelPhase.CONNECTED) {
            // A manual intent always cancels any pending automatic recovery.
            connectionDesired = false
            recoveryPending = false
            recoveryAttempts = 0
            if (phase == TunnelPhase.DISCONNECTED || phase == TunnelPhase.FAILED) {
                phase = TunnelPhase.IDLE
            }
            return null
        }

        generation += 1
        connectionDesired = false
        recoveryPending = false
        recoveryAttempts = 0
        phase = TunnelPhase.STOPPING
        return generation
    }

    @Synchronized
    fun completeDisconnect(operation: Long) {
        if (operation != generation || phase != TunnelPhase.STOPPING) return
        phase = TunnelPhase.IDLE
        connectionDesired = false
        recoveryPending = false
        recoveryAttempts = 0
    }

    @Synchronized
    fun failDisconnect(operation: Long, backendStillUp: Boolean) {
        if (operation != generation || phase != TunnelPhase.STOPPING) return
        phase = if (backendStillUp) TunnelPhase.CONNECTED else TunnelPhase.DISCONNECTED
        // A failed manual disconnect must never silently arm auto-reconnect.
        connectionDesired = false
        recoveryPending = false
        recoveryAttempts = 0
    }

    @Synchronized
    fun canAttemptRecovery(): Boolean = canAttemptRecoveryLocked()

    @Synchronized
    fun snapshot(): TunnelLifecycleSnapshot = TunnelLifecycleSnapshot(
        phase = phase,
        connectionDesired = connectionDesired,
        recoveryPending = recoveryPending,
        generation = generation,
        recoveryAttempts = recoveryAttempts
    )

    private fun canAttemptRecoveryLocked(): Boolean =
        phase == TunnelPhase.DISCONNECTED && connectionDesired && recoveryPending &&
            recoveryAttempts < MAX_RECOVERY_ATTEMPTS
}
