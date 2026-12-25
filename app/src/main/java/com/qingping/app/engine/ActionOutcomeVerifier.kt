package com.qingping.app.engine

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
    val usedAccessibilityClick: Boolean = false
)

data class PostActionObservation(
    val observedPackage: String?,
    val observedActivity: String?,
    val observedWindowId: Int?,
    val isScreenInteractive: Boolean,
    val isExternalLandingPackage: Boolean,
    val isTransientSystemPackage: Boolean,
    val sameAdCandidateStillPresent: Boolean,
    val adEvidenceNearActedBounds: Boolean,
    val rootAvailable: Boolean
)

data class VerificationResult(
    val outcome: VerificationOutcome,
    val reasonCode: String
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

    /**
     * Returns true when [pkg] represents an external landing destination different from
     * [sourcePkg] — such as a launcher, browser, app store, e-commerce app, or unknown external
     * app not listed in [safeBridgePackages].
     */
    fun isExternalLandingPackage(
        pkg: String?,
        sourcePkg: String,
        launcherPackages: Set<String>,
        safeBridgePackages: Set<String>
    ): Boolean {
        if (pkg.isNullOrBlank() || pkg == sourcePkg) return false
        if (pkg in launcherPackages) return true
        if (pkg in safeBridgePackages) return false
        if (isTransientSystemPackage(pkg)) return false
        return true
    }

    fun evaluate(
        snapshot: PendingActionSnapshot,
        obs: PostActionObservation
    ): VerificationResult {
        if (!obs.isScreenInteractive) {
            return VerificationResult(VerificationOutcome.UNVERIFIED, "screen_off")
        }
        if (obs.isTransientSystemPackage) {
            return VerificationResult(VerificationOutcome.UNVERIFIED, "transient_system")
        }
        if (obs.observedPackage.isNullOrBlank()) {
            return VerificationResult(VerificationOutcome.UNVERIFIED, "no_package")
        }

        if (obs.observedPackage != snapshot.sourcePackage) {
            return if (obs.isExternalLandingPackage) {
                VerificationResult(VerificationOutcome.SUSPECTED_MISCLICK, "jumped_external_landing")
            } else {
                VerificationResult(VerificationOutcome.UNVERIFIED, "switched_safe_package")
            }
        }

        // Still in the source package.
        if (obs.sameAdCandidateStillPresent) {
            return VerificationResult(VerificationOutcome.NO_EFFECT, "same_candidate_still_present")
        }
        if (obs.adEvidenceNearActedBounds) {
            return VerificationResult(VerificationOutcome.NO_EFFECT, "ad_evidence_near_bounds")
        }
        if (snapshot.sourceActivity != null &&
            obs.observedActivity != null &&
            obs.observedActivity != snapshot.sourceActivity
        ) {
            return VerificationResult(VerificationOutcome.CONFIRMED_SKIPPED, "activity_changed")
        }
        if (obs.rootAvailable) {
            return VerificationResult(VerificationOutcome.CONFIRMED_SKIPPED, "target_disappeared")
        }
        return VerificationResult(VerificationOutcome.UNVERIFIED, "no_fresh_root")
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

    private fun isTransientSystemPackage(pkg: String): Boolean {
        return pkg == "com.android.systemui" ||
            pkg == "android" ||
            pkg == "com.android.intentresolver" ||
            pkg.contains("inputmethod", ignoreCase = true) ||
            pkg.contains("permissioncontroller", ignoreCase = true) ||
            pkg == "com.tencent.wetype" ||
            pkg == "com.baidu.input" ||
            pkg == "com.baidu.input_huawei" ||
            pkg == "com.samsung.android.honeyboard"
    }
}
