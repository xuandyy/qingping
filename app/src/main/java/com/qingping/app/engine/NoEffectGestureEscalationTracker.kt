package com.qingping.app.engine

enum class NoEffectEscalationDirective {
    NORMAL,
    ESCALATE_TO_GESTURE,
    EXHAUSTED
}

/**
 * Tracks short-lived per-splash-window Layer 1 NO_EFFECT outcomes so that when an app's
 * Accessibility ACTION_CLICK reports success without dismissing the splash ad (e.g. Huawei Petal
 * Ads / HiAd), the retry escalates once to a verified coordinate tap gesture, and if that also has
 * NO_EFFECT, stops repeating futile Layer 1 clicks so safe Layer 2 OCR fallback can take over.
 */
class NoEffectGestureEscalationTracker(
    private val ttlMs: Long = DEFAULT_TTL_MS
) {
    private data class EscalationEntry(
        val packageName: String,
        val windowId: Int?,
        val actedBounds: UiRect?,
        val recordedAtMs: Long,
        var gestureUsed: Boolean
    )

    private val entries = ArrayList<EscalationEntry>()

    @Synchronized
    fun recordAccessibilityNoEffect(
        packageName: String,
        windowId: Int?,
        actedBounds: UiRect?,
        nowMs: Long,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        pruneExpired(nowMs)
        // Delayed duplicate callbacks must not reset a used/exhausted entry or extend its TTL.
        if (findMatchingEntry(packageName, windowId, actedBounds, screenWidth, screenHeight) != null) return false
        entries.add(EscalationEntry(packageName, windowId, actedBounds, nowMs, false))
        trimToMaxSize()
        return true
    }

    @Synchronized
    fun markGestureAttempted(
        packageName: String,
        windowId: Int?,
        actedBounds: UiRect?,
        screenWidth: Int,
        screenHeight: Int,
        nowMs: Long
    ) {
        pruneExpired(nowMs)
        val entry = findMatchingEntry(packageName, windowId, actedBounds, screenWidth, screenHeight) ?: return
        entry.gestureUsed = true
    }

    @Synchronized
    fun recordGestureNoEffect(
        packageName: String,
        windowId: Int?,
        actedBounds: UiRect?,
        screenWidth: Int,
        screenHeight: Int,
        nowMs: Long
    ) {
        pruneExpired(nowMs)
        val existing = findMatchingEntry(packageName, windowId, actedBounds, screenWidth, screenHeight)
        if (existing != null) {
            existing.gestureUsed = true
        } else {
            entries.add(
                EscalationEntry(
                    packageName = packageName,
                    windowId = windowId,
                    actedBounds = actedBounds,
                    recordedAtMs = nowMs,
                    gestureUsed = true
                )
            )
            trimToMaxSize()
        }
    }

    @Synchronized
    fun evaluate(
        packageName: String,
        windowId: Int?,
        candidateBounds: UiRect?,
        screenWidth: Int,
        screenHeight: Int,
        nowMs: Long
    ): NoEffectEscalationDirective {
        pruneExpired(nowMs)
        val entry = findMatchingEntry(packageName, windowId, candidateBounds, screenWidth, screenHeight)
            ?: return NoEffectEscalationDirective.NORMAL
        return if (entry.gestureUsed) NoEffectEscalationDirective.EXHAUSTED
        else NoEffectEscalationDirective.ESCALATE_TO_GESTURE
    }

    @Synchronized
    fun clearPackage(packageName: String) {
        entries.removeAll { it.packageName == packageName }
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    private fun pruneExpired(nowMs: Long) {
        entries.removeAll { entry -> nowMs - entry.recordedAtMs > ttlMs }
    }

    private fun findMatchingEntry(
        packageName: String,
        windowId: Int?,
        bounds: UiRect?,
        screenWidth: Int,
        screenHeight: Int
    ): EscalationEntry? {
        return entries.lastOrNull { entry ->
            entry.packageName == packageName &&
                (entry.windowId == null || windowId == null || entry.windowId == windowId) &&
                (entry.actedBounds == null || bounds == null ||
                    ActionOutcomeVerifier.isNearBounds(entry.actedBounds, bounds, screenWidth, screenHeight))
        }
    }

    private fun trimToMaxSize() {
        while (entries.size > MAX_ENTRIES) {
            entries.removeAt(0)
        }
    }

    companion object {
        const val DEFAULT_TTL_MS = 8_000L
        private const val MAX_ENTRIES = 16
    }
}
