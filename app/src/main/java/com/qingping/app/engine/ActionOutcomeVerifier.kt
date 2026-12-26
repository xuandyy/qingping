package com.qingping.app.engine

import com.qingping.app.model.BlockAttempt
import com.qingping.app.model.BlockType
import com.qingping.app.model.RuleSource
import com.qingping.app.model.VerificationOutcome

data class PendingActionSnapshot(
    val actionId: Long,
    val sourcePackage: String,
    val sourceActivity: String?,
    val windowId: Int?,
    val blockType: BlockType,
    val ruleLabel: String,
    val ruleSource: RuleSource,
    val actedBounds: UiRect?,
    val wasOcr: Boolean,
    val actionElapsedMs: Long,
    val usedAccessibilityClick: Boolean = false,
    val attempt: BlockAttempt = BlockAttempt()
)

data class PostActionObservation(
    val observedPackage: String?,
    val observedActivity: String?,
    val observedWindowId: Int?,
    val isScreenInteractive: Boolean,
    val isTransientSystemPackage: Boolean,
    val sameAdCandidateStillPresent: Boolean,
    val unresolvedAdEvidence: Boolean,
    val rootAvailable: Boolean
)

data class VerificationResult(
    val outcome: VerificationOutcome,
    val reasonCode: String,
    val recheck: Boolean = false
)

/**
 * Pure JVM post-action verification evaluator that classifies whether a skip/cancel action
 * actually dismissed the ad, had no effect, triggered a suspected external misclick, or remains
 * unverified due to transient/unavailable UI state.
 */
object ActionOutcomeVerifier {

    const val DEFAULT_VERIFY_DELAY_MS = 650L
    const val MAX_VERIFY_WINDOW_MS = 1_200L

    private const val NEAR_WIDTH_TOLERANCE_RATIO = 0.08f
    private const val NEAR_HEIGHT_TOLERANCE_RATIO = 0.06f

    // Conservative attribution for statistics only. Never use this list to drive BACK or a tap.
    private val commonDestinations = setOf(
        "com.android.chrome", "com.android.browser", "com.vivo.browser", "com.huawei.browser",
        "com.android.vending", "com.xiaomi.market", "com.bbk.appstore", "com.huawei.appmarket",
        "com.taobao.taobao", "com.jingdong.app.mall", "com.xunmeng.pinduoduo"
    )

    fun isExternalLandingPackage(
        pkg: String?,
        sourcePkg: String,
        launcherPackages: Set<String>,
        safeBridgePackages: Set<String>
    ): Boolean {
        if (pkg.isNullOrBlank() || pkg == sourcePkg) return false
        if (pkg in launcherPackages) return false
        if (pkg in safeBridgePackages) return false
        return pkg in commonDestinations
    }

    fun evaluateSwitch(
        snapshot: PendingActionSnapshot,
        pkg: String,
        elapsedNow: Long,
        directWindowChange: Boolean,
        launcherPackages: Set<String>,
        safeBridgePackages: Set<String>
    ): VerificationResult = when {
        pkg in launcherPackages -> VerificationResult(VerificationOutcome.UNVERIFIED, "returned_home")
        directWindowChange && elapsedNow - snapshot.actionElapsedMs in 0L..DEFAULT_VERIFY_DELAY_MS &&
            isExternalLandingPackage(pkg, snapshot.sourcePackage, launcherPackages, safeBridgePackages) ->
            VerificationResult(VerificationOutcome.SUSPECTED_MISCLICK, "jumped_external_landing")
        else -> VerificationResult(VerificationOutcome.UNVERIFIED, "switched_package")
    }

    fun sameTarget(snapshot: PendingActionSnapshot, windowId: Int, bounds: UiRect, label: String): Boolean {
        val acted = snapshot.actedBounds ?: return false
        return snapshot.windowId == windowId && (snapshot.wasOcr || label == snapshot.ruleLabel) &&
            bounds.isNonEmpty && acted.centerX in bounds.left until bounds.right &&
            acted.centerY in bounds.top until bounds.bottom
    }

    fun evaluate(
        snapshot: PendingActionSnapshot,
        obs: PostActionObservation,
        previous: PostActionObservation? = null
    ): VerificationResult {
        fun uncertain(reason: String) =
            VerificationResult(VerificationOutcome.UNVERIFIED, reason, recheck = previous == null)

        if (!obs.isScreenInteractive) return VerificationResult(VerificationOutcome.UNVERIFIED, "screen_off")
        if (obs.isTransientSystemPackage) return uncertain("transient_system")
        if (obs.observedPackage.isNullOrBlank()) return uncertain("no_package")
        if (!obs.rootAvailable) return uncertain("no_fresh_root")
        if (obs.observedPackage != snapshot.sourcePackage) {
            return VerificationResult(VerificationOutcome.UNVERIFIED, "switched_package")
        }

        if (obs.sameAdCandidateStillPresent) {
            if (previous?.sameAdCandidateStillPresent == true &&
                obs.observedWindowId == snapshot.windowId && previous.observedWindowId == snapshot.windowId
            ) {
                return VerificationResult(VerificationOutcome.NO_EFFECT, "same_candidate_still_present")
            }
            return uncertain("candidate_needs_recheck")
        }
        if (obs.unresolvedAdEvidence) return uncertain("ad_evidence_without_target")
        val changed = snapshot.sourceActivity != null && obs.observedActivity != null &&
            obs.observedActivity != snapshot.sourceActivity
        return VerificationResult(VerificationOutcome.CONFIRMED_SKIPPED,
            if (changed) "activity_changed" else "target_disappeared")
    }

    /**
     * Returns true when [a] and [b] overlap or fall within 8% screen width and 6% screen height
     * of each other.
     */
    fun isNearBounds(
        a: UiRect,
        b: UiRect,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        if (!a.isNonEmpty || !b.isNonEmpty) return false
        val directOverlap = a.left < b.right &&
            a.right > b.left &&
            a.top < b.bottom &&
            a.bottom > b.top
        if (directOverlap) return true

        val tolX = (screenWidth.coerceAtLeast(0) * NEAR_WIDTH_TOLERANCE_RATIO).toInt()
        val tolY = (screenHeight.coerceAtLeast(0) * NEAR_HEIGHT_TOLERANCE_RATIO).toInt()
        return a.left - tolX <= b.right &&
            a.right + tolX >= b.left &&
            a.top - tolY <= b.bottom &&
            a.bottom + tolY >= b.top
    }
}
