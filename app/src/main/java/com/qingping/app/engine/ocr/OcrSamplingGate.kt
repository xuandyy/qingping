package com.qingping.app.engine.ocr

sealed interface ScheduleDecision {
    data class CaptureNow(val sessionId: Long) : ScheduleDecision
    data class DelayUntil(val delayMs: Long, val sessionId: Long) : ScheduleDecision
    data class Skip(val reason: String) : ScheduleDecision
}

class OcrSamplingGate(
    val splashWindowMs: Long = DEFAULT_SPLASH_WINDOW_MS,
    val initialSettleDelayMs: Long = DEFAULT_INITIAL_SETTLE_DELAY_MS,
    val minCaptureIntervalMs: Long = DEFAULT_MIN_CAPTURE_INTERVAL_MS,
    val maxAttemptsPerWindow: Int = DEFAULT_MAX_ATTEMPTS_PER_WINDOW
) {
    var sessionId: Long = 0L
        private set

    var activePackage: String? = null
        private set

    var windowStartedAtMs: Long = 0L
        private set

    var attemptsInWindow: Int = 0
        private set

    var lastCaptureStartedAtMs: Long = 0L
        private set

    var inFlight: Boolean = false
        private set

    private var paused = false

    var vetoedForSession: Boolean = false
        private set

    var completedForSession: Boolean = false
        private set

    var lastInvalidationReason: String? = null
        private set

    @Synchronized
    fun onPackageEntered(packageName: String, elapsedNow: Long): Long {
        sessionId += 1L
        activePackage = packageName
        windowStartedAtMs = elapsedNow
        attemptsInWindow = 0
        lastCaptureStartedAtMs = 0L
        inFlight = false
        paused = false
        vetoedForSession = false
        completedForSession = false
        lastInvalidationReason = null
        return sessionId
    }

    @Synchronized
    fun onSessionInvalidated(reason: String) {
        sessionId += 1L
        activePackage = null
        windowStartedAtMs = 0L
        attemptsInWindow = 0
        lastCaptureStartedAtMs = 0L
        inFlight = false
        paused = false
        vetoedForSession = false
        completedForSession = false
        lastInvalidationReason = reason
    }

    @Synchronized
    fun onLayer1Handled() {
        completedForSession = true
        inFlight = false
        sessionId += 1L
    }

    @Synchronized
    fun onLayer1SafetyVeto() {
        vetoedForSession = true
        inFlight = false
        sessionId += 1L
    }

    // Retire in-flight results without opening a new time window or refilling attempts.
    @Synchronized
    fun pauseForRecheck(pkg: String, now: Long): Long? {
        if (!isSessionStillValid(sessionId, pkg, now)) return null
        paused = true
        inFlight = false
        return ++sessionId
    }

    @Synchronized
    fun needsRecheck(id: Long, pkg: String, now: Long): Boolean =
        paused && sessionId == id && activePackage == pkg && !completedForSession && !vetoedForSession &&
            now - windowStartedAtMs in 0L until splashWindowMs

    @Synchronized
    fun resumeAfterSafeScan(pkg: String, now: Long): Boolean {
        if (!needsRecheck(sessionId, pkg, now)) return false
        paused = false
        return true
    }

    @Synchronized
    fun evaluateSchedule(packageName: String, elapsedNow: Long): ScheduleDecision {
        val currentPkg = activePackage
        if (currentPkg == null || currentPkg != packageName) {
            return ScheduleDecision.Skip("package_mismatch")
        }
        if (completedForSession) {
            return ScheduleDecision.Skip("session_completed")
        }
        if (vetoedForSession) {
            return ScheduleDecision.Skip("session_vetoed")
        }
        if (paused) return ScheduleDecision.Skip("awaiting_safe_scan")
        if (inFlight) {
            return ScheduleDecision.Skip("capture_in_flight")
        }
        if (attemptsInWindow >= maxAttemptsPerWindow) {
            return ScheduleDecision.Skip("max_attempts_reached")
        }

        val elapsedInWindow = elapsedNow - windowStartedAtMs
        if (elapsedInWindow < 0L) {
            return ScheduleDecision.Skip("invalid_timestamp")
        }
        if (elapsedInWindow >= splashWindowMs) {
            return ScheduleDecision.Skip("splash_window_expired")
        }

        if (attemptsInWindow == 0) {
            val settleRemaining = initialSettleDelayMs - elapsedInWindow
            if (settleRemaining > 0L) {
                if (elapsedInWindow + settleRemaining >= splashWindowMs) {
                    return ScheduleDecision.Skip("splash_window_expired")
                }
                return ScheduleDecision.DelayUntil(
                    delayMs = settleRemaining,
                    sessionId = sessionId
                )
            }
            return ScheduleDecision.CaptureNow(sessionId = sessionId)
        }

        val sinceLastCapture = elapsedNow - lastCaptureStartedAtMs
        val intervalRemaining = minCaptureIntervalMs - sinceLastCapture
        if (intervalRemaining > 0L) {
            if (elapsedInWindow + intervalRemaining >= splashWindowMs) {
                return ScheduleDecision.Skip("splash_window_expired")
            }
            return ScheduleDecision.DelayUntil(
                delayMs = intervalRemaining,
                sessionId = sessionId
            )
        }

        return ScheduleDecision.CaptureNow(sessionId = sessionId)
    }

    @Synchronized
    fun markCaptureStarted(sessionId: Long, elapsedNow: Long): Boolean {
        if (sessionId != this.sessionId) return false
        if (activePackage == null) return false
        if (paused || completedForSession || vetoedForSession || inFlight) return false
        if (attemptsInWindow >= maxAttemptsPerWindow) return false

        val elapsedInWindow = elapsedNow - windowStartedAtMs
        if (elapsedInWindow < 0L || elapsedInWindow >= splashWindowMs) return false

        attemptsInWindow += 1
        lastCaptureStartedAtMs = elapsedNow
        inFlight = true
        return true
    }

    @Synchronized
    fun markCaptureFinished(sessionId: Long, succeededTap: Boolean) {
        if (sessionId != this.sessionId) return
        inFlight = false
        if (succeededTap) {
            completedForSession = true
        }
    }

    @Synchronized
    fun isSessionStillValid(
        sessionId: Long,
        currentPackage: String?,
        elapsedNow: Long
    ): Boolean {
        if (sessionId != this.sessionId) return false
        val pkg = activePackage ?: return false
        if (currentPackage == null || currentPackage != pkg) return false
        if (paused || completedForSession || vetoedForSession) return false

        val elapsedInWindow = elapsedNow - windowStartedAtMs
        return elapsedInWindow in 0L until splashWindowMs
    }

    companion object {
        const val DEFAULT_SPLASH_WINDOW_MS = 9_500L
        const val DEFAULT_INITIAL_SETTLE_DELAY_MS = 350L
        const val DEFAULT_MIN_CAPTURE_INTERVAL_MS = 1_150L
        const val DEFAULT_MAX_ATTEMPTS_PER_WINDOW = 5
    }
}
