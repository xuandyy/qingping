package com.qingping.app.engine

enum class SessionTrigger {
    NONE,
    WARM_RESUME,
    MINI_PROGRAM_ENTERED
}

/**
 * Pure JVM state machine tracking two splash-ad scanning windows using monotonic elapsed time:
 * 1. Warm resume window (default 5s): returning to the same app after screen lock/unlock or
 *    a SystemUI interruption lasting at least [minInterruptGapMs] (default 1.5s).
 *    Strictly suppressed after observing a system photo/file picker until a real package change
 *    or screen unlock. Only unlocks ad-skipping scanning; never alters MisTapJumpGuard pullback.
 * 2. Mini-program host window (default 7s): entering a WeChat or Alipay mini-program container
 *    activity (excluding payment/auth/login/verify/password activities) or switching to a
 *    different mini-program activity instance.
 */
class WarmResumeAndMiniProgramTracker(
    private val warmResumeWindowMs: Long = DEFAULT_WARM_RESUME_WINDOW_MS,
    private val minInterruptGapMs: Long = DEFAULT_MIN_INTERRUPT_GAP_MS,
    private val miniProgramWindowMs: Long = DEFAULT_MINI_PROGRAM_WINDOW_MS
) {
    private var lastForegroundPackage: String? = null
    private var lastMiniProgramActivity: String? = null

    private var pendingInterruptAtMs: Long = NO_TIME
    private var screenOffAtMs: Long = NO_TIME
    private var pendingUnlockResume: Boolean = false
    private var systemPickerSuppressed: Boolean = false

    private var warmResumePackage: String? = null
    private var warmResumeOpenedAtMs: Long = NO_TIME

    private var miniProgramPackage: String? = null
    private var miniProgramOpenedAtMs: Long = NO_TIME

    @Synchronized
    fun onSystemUiInterrupt(nowMs: Long) {
        if (lastForegroundPackage == null) return
        if (pendingInterruptAtMs == NO_TIME) {
            pendingInterruptAtMs = nowMs
        }
    }

    @Synchronized
    fun onScreenOff(nowMs: Long) {
        screenOffAtMs = nowMs
        pendingUnlockResume = false
        pendingInterruptAtMs = NO_TIME
        clearWarmResumeWindow()
        clearMiniProgramWindow()
    }

    @Synchronized
    fun onScreenUnlocked(nowMs: Long) {
        systemPickerSuppressed = false
        pendingInterruptAtMs = NO_TIME
        if (lastForegroundPackage != null) {
            pendingUnlockResume = true
        }
        screenOffAtMs = NO_TIME
    }

    @Synchronized
    fun onSystemPickerObserved(nowMs: Long) {
        systemPickerSuppressed = true
        pendingInterruptAtMs = NO_TIME
        pendingUnlockResume = false
        clearWarmResumeWindow()
    }

    @Synchronized
    fun onForegroundChanged(
        packageName: String,
        activityName: String?,
        nowMs: Long,
        warmResumeEnabled: Boolean,
        miniProgramEnabled: Boolean
    ): SessionTrigger {
        if (packageName.isBlank()) return SessionTrigger.NONE

        val previousPackage = lastForegroundPackage
        val isSamePackage = previousPackage != null && previousPackage == packageName
        val isMiniProgram = isMiniProgramHost(packageName, activityName)

        if (!isSamePackage) {
            // Real package switch clears picker suppression, pending interrupts, and stale windows.
            systemPickerSuppressed = false
            pendingInterruptAtMs = NO_TIME
            pendingUnlockResume = false
            clearWarmResumeWindow()
            clearMiniProgramWindow()
            lastMiniProgramActivity = null
            lastForegroundPackage = packageName

            if (isMiniProgram && !activityName.isNullOrBlank()) {
                lastMiniProgramActivity = activityName
                if (miniProgramEnabled) {
                    miniProgramPackage = packageName
                    miniProgramOpenedAtMs = nowMs
                    return SessionTrigger.MINI_PROGRAM_ENTERED
                }
            }
            return SessionTrigger.NONE
        }

        // Same foreground package: check warm-resume trigger first (respecting picker suppression).
        var trigger = SessionTrigger.NONE
        if (systemPickerSuppressed) {
            // Suppress warm resume until a real package change or screen unlock.
            pendingInterruptAtMs = NO_TIME
            pendingUnlockResume = false
        } else {
            val interruptElapsed = if (pendingInterruptAtMs != NO_TIME) {
                nowMs - pendingInterruptAtMs
            } else {
                -1L
            }
            val qualifiedInterrupt = pendingInterruptAtMs != NO_TIME &&
                interruptElapsed >= minInterruptGapMs
            val qualifiedUnlock = pendingUnlockResume

            if (qualifiedUnlock || qualifiedInterrupt) {
                pendingInterruptAtMs = NO_TIME
                pendingUnlockResume = false
                if (warmResumeEnabled) {
                    warmResumePackage = packageName
                    warmResumeOpenedAtMs = nowMs
                    trigger = SessionTrigger.WARM_RESUME
                }
            } else if (pendingInterruptAtMs != NO_TIME) {
                // Returned too quickly from SystemUI; consume interrupt without opening window.
                pendingInterruptAtMs = NO_TIME
            }
        }

        // Track mini-program container transitions within the same host package.
        if (isMiniProgram && !activityName.isNullOrBlank()) {
            val enteredNewMiniProgram = lastMiniProgramActivity == null ||
                lastMiniProgramActivity != activityName
            lastMiniProgramActivity = activityName
            if (enteredNewMiniProgram && miniProgramEnabled) {
                miniProgramPackage = packageName
                miniProgramOpenedAtMs = nowMs
                if (trigger == SessionTrigger.NONE) {
                    trigger = SessionTrigger.MINI_PROGRAM_ENTERED
                }
            }
        } else if (!activityName.isNullOrBlank()) {
            // Explicitly transitioned to a non-mini-program activity in the host package.
            lastMiniProgramActivity = null
            clearMiniProgramWindow()
        }

        return trigger
    }

    @Synchronized
    fun isWithinWarmResumeWindow(packageName: String, nowMs: Long): Boolean {
        val activePkg = warmResumePackage ?: return false
        if (activePkg != packageName || warmResumeOpenedAtMs == NO_TIME) return false
        val elapsed = nowMs - warmResumeOpenedAtMs
        return elapsed in 0L..warmResumeWindowMs
    }

    @Synchronized
    fun isWithinMiniProgramWindow(
        packageName: String,
        activityName: String?,
        nowMs: Long
    ): Boolean {
        val activePkg = miniProgramPackage ?: return false
        if (activePkg != packageName || miniProgramOpenedAtMs == NO_TIME) return false
        if (!activityName.isNullOrBlank()) {
            if (!isMiniProgramHost(packageName, activityName)) return false
            if (lastMiniProgramActivity != null && activityName != lastMiniProgramActivity) {
                return false
            }
        }
        val elapsed = nowMs - miniProgramOpenedAtMs
        return elapsed in 0L..miniProgramWindowMs
    }

    fun isMiniProgramHost(packageName: String?, activityName: String?): Boolean {
        return Companion.isMiniProgramHost(packageName, activityName)
    }

    @Synchronized
    fun reset() {
        lastForegroundPackage = null
        lastMiniProgramActivity = null
        pendingInterruptAtMs = NO_TIME
        screenOffAtMs = NO_TIME
        pendingUnlockResume = false
        systemPickerSuppressed = false
        clearWarmResumeWindow()
        clearMiniProgramWindow()
    }

    private fun clearWarmResumeWindow() {
        warmResumePackage = null
        warmResumeOpenedAtMs = NO_TIME
    }

    private fun clearMiniProgramWindow() {
        miniProgramPackage = null
        miniProgramOpenedAtMs = NO_TIME
    }

    companion object {
        const val DEFAULT_WARM_RESUME_WINDOW_MS = 5_000L
        const val DEFAULT_MIN_INTERRUPT_GAP_MS = 1_500L
        const val DEFAULT_MINI_PROGRAM_WINDOW_MS = 7_000L

        const val WECHAT_PACKAGE = "com.tencent.mm"
        const val ALIPAY_PACKAGE = "com.eg.android.AlipayGphone"

        private const val NO_TIME = Long.MIN_VALUE

        private val WECHAT_MINI_PROGRAM_MARKERS = listOf(
            "AppBrandUI",
            "AppBrandPluginUI"
        )

        private val ALIPAY_MINI_PROGRAM_MARKERS = listOf(
            "XRiverActivity",
            "NebulaActivity",
            "H5Activity"
        )

        private val EXCLUDED_ACTIVITY_TOKENS = listOf(
            "Pay",
            "Cashier",
            "Auth",
            "Login",
            "Verify",
            "Password"
        )

        private val BRAND_PACKAGE_SEGMENTS = setOf(
            "alipay",
            "alipaygphone"
        )

        fun isMiniProgramHost(packageName: String?, activityName: String?): Boolean {
            if (packageName.isNullOrBlank() || activityName.isNullOrBlank()) return false
            if (hasExcludedSensitiveActivityToken(activityName)) return false

            return when (packageName) {
                WECHAT_PACKAGE -> WECHAT_MINI_PROGRAM_MARKERS.any { marker ->
                    activityName.contains(marker)
                }

                ALIPAY_PACKAGE -> ALIPAY_MINI_PROGRAM_MARKERS.any { marker ->
                    activityName.contains(marker)
                }

                else -> false
            }
        }

        private fun hasExcludedSensitiveActivityToken(activityName: String): Boolean {
            val segments = activityName.split('.', '$')
            for (segment in segments) {
                if (segment.isBlank()) continue
                if (segment.lowercase() in BRAND_PACKAGE_SEGMENTS) continue
                if (EXCLUDED_ACTIVITY_TOKENS.any { token ->
                        segment.contains(token, ignoreCase = true)
                    }
                ) {
                    return true
                }
            }
            return false
        }
    }
}
