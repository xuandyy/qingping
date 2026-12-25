package com.qingping.app.engine

import com.qingping.app.model.BlockType
import com.qingping.app.model.RuleSource
import com.qingping.app.model.VerificationOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionOutcomeVerifierTest {

    private fun snapshot(
        sourcePackage: String = "com.example.app",
        sourceActivity: String? = "com.example.app.SplashActivity",
        windowId: Int? = 12,
        actedBounds: UiRect? = UiRect(860, 100, 1020, 160),
        wasOcr: Boolean = false
    ) = PendingActionSnapshot(
        actionId = 101L,
        sourcePackage = sourcePackage,
        sourceActivity = sourceActivity,
        windowId = windowId,
        blockType = if (wasOcr) BlockType.OCR_SPLASH_SKIP else BlockType.SPLASH_SKIP,
        ruleLabel = if (wasOcr) "OCR:倒计时跳过" else "跳过",
        ruleSource = RuleSource.entries.first(),
        actedBounds = actedBounds,
        wasOcr = wasOcr,
        actionElapsedMs = 10_000L
    )

    private fun observation(
        observedPackage: String? = "com.example.app",
        observedActivity: String? = "com.example.app.SplashActivity",
        observedWindowId: Int? = 12,
        isScreenInteractive: Boolean = true,
        isExternalLandingPackage: Boolean = false,
        isTransientSystemPackage: Boolean = false,
        sameAdCandidateStillPresent: Boolean = false,
        adEvidenceNearActedBounds: Boolean = false,
        rootAvailable: Boolean = true
    ) = PostActionObservation(
        observedPackage = observedPackage,
        observedActivity = observedActivity,
        observedWindowId = observedWindowId,
        isScreenInteractive = isScreenInteractive,
        isExternalLandingPackage = isExternalLandingPackage,
        isTransientSystemPackage = isTransientSystemPackage,
        sameAdCandidateStillPresent = sameAdCandidateStillPresent,
        adEvidenceNearActedBounds = adEvidenceNearActedBounds,
        rootAvailable = rootAvailable
    )

    @Test
    fun verificationTimingConstantsMatchSpec() {
        assertEquals(650L, ActionOutcomeVerifier.DEFAULT_VERIFY_DELAY_MS)
        assertEquals(1_200L, ActionOutcomeVerifier.MAX_VERIFY_WINDOW_MS)
    }

    @Test
    fun screenOffTransientSystemOrMissingPackageReturnsUnverified() {
        val snap = snapshot()

        val screenOff = ActionOutcomeVerifier.evaluate(snap, observation(isScreenInteractive = false))
        assertEquals(VerificationOutcome.UNVERIFIED, screenOff.outcome)
        assertEquals("screen_off", screenOff.reasonCode)

        val transientSys = ActionOutcomeVerifier.evaluate(snap, observation(isTransientSystemPackage = true))
        assertEquals(VerificationOutcome.UNVERIFIED, transientSys.outcome)
        assertEquals("transient_system", transientSys.reasonCode)

        val noPkg = ActionOutcomeVerifier.evaluate(snap, observation(observedPackage = null))
        assertEquals(VerificationOutcome.UNVERIFIED, noPkg.outcome)
        assertEquals("no_package", noPkg.reasonCode)
    }

    @Test
    fun packageSwitchToExternalLandingMarksSuspectedMisclick() {
        val snap = snapshot()

        val misclick = ActionOutcomeVerifier.evaluate(
            snap,
            observation(
                observedPackage = "com.android.chrome",
                isExternalLandingPackage = true
            )
        )
        assertEquals(VerificationOutcome.SUSPECTED_MISCLICK, misclick.outcome)
        assertEquals("jumped_external_landing", misclick.reasonCode)

        val safeSwitch = ActionOutcomeVerifier.evaluate(
            snap,
            observation(
                observedPackage = "com.tencent.mm",
                isExternalLandingPackage = false
            )
        )
        assertEquals(VerificationOutcome.UNVERIFIED, safeSwitch.outcome)
        assertEquals("switched_safe_package", safeSwitch.reasonCode)
    }

    @Test
    fun samePackageAdStillPresentOrNearBoundsMarksNoEffect() {
        val snap = snapshot()

        val stillPresent = ActionOutcomeVerifier.evaluate(
            snap,
            observation(sameAdCandidateStillPresent = true)
        )
        assertEquals(VerificationOutcome.NO_EFFECT, stillPresent.outcome)
        assertEquals("same_candidate_still_present", stillPresent.reasonCode)

        val nearBounds = ActionOutcomeVerifier.evaluate(
            snap,
            observation(adEvidenceNearActedBounds = true)
        )
        assertEquals(VerificationOutcome.NO_EFFECT, nearBounds.outcome)
        assertEquals("ad_evidence_near_bounds", nearBounds.reasonCode)
    }

    @Test
    fun samePackageActivityChangedOrTargetDisappearedMarksConfirmedSkipped() {
        val snap = snapshot()

        val activityChanged = ActionOutcomeVerifier.evaluate(
            snap,
            observation(
                observedActivity = "com.example.app.MainActivity",
                rootAvailable = false
            )
        )
        assertEquals(VerificationOutcome.CONFIRMED_SKIPPED, activityChanged.outcome)
        assertEquals("activity_changed", activityChanged.reasonCode)

        val targetDisappeared = ActionOutcomeVerifier.evaluate(
            snap,
            observation(
                observedActivity = "com.example.app.SplashActivity",
                rootAvailable = true
            )
        )
        assertEquals(VerificationOutcome.CONFIRMED_SKIPPED, targetDisappeared.outcome)
        assertEquals("target_disappeared", targetDisappeared.reasonCode)

        val noFreshRoot = ActionOutcomeVerifier.evaluate(
            snap,
            observation(
                observedActivity = "com.example.app.SplashActivity",
                rootAvailable = false
            )
        )
        assertEquals(VerificationOutcome.UNVERIFIED, noFreshRoot.outcome)
        assertEquals("no_fresh_root", noFreshRoot.reasonCode)
    }

    @Test
    fun isExternalLandingPackageClassifiesLaunchersBrowsersStoresAndSafeBridges() {
        val launchers = setOf("com.miui.home", "com.android.launcher3")
        val safeBridges = setOf("com.tencent.mm", "com.eg.android.AlipayGphone")
        val source = "com.example.news"

        assertFalse(ActionOutcomeVerifier.isExternalLandingPackage(null, source, launchers, safeBridges))
        assertFalse(ActionOutcomeVerifier.isExternalLandingPackage(source, source, launchers, safeBridges))
        assertFalse(ActionOutcomeVerifier.isExternalLandingPackage("com.tencent.mm", source, launchers, safeBridges))
        assertFalse(ActionOutcomeVerifier.isExternalLandingPackage("com.android.systemui", source, launchers, safeBridges))
        assertFalse(
            ActionOutcomeVerifier.isExternalLandingPackage(
                "com.google.android.permissioncontroller",
                source,
                launchers,
                safeBridges
            )
        )

        assertTrue(ActionOutcomeVerifier.isExternalLandingPackage("com.miui.home", source, launchers, safeBridges))
        assertTrue(ActionOutcomeVerifier.isExternalLandingPackage("com.android.chrome", source, launchers, safeBridges))
        assertTrue(ActionOutcomeVerifier.isExternalLandingPackage("com.xiaomi.market", source, launchers, safeBridges))
        assertTrue(ActionOutcomeVerifier.isExternalLandingPackage("com.taobao.taobao", source, launchers, safeBridges))
        assertTrue(ActionOutcomeVerifier.isExternalLandingPackage("com.unknown.landing", source, launchers, safeBridges))
    }

    @Test
    fun isNearBoundsRespectsOverlapAndEightBySixPercentTolerance() {
        val w = 1080 // 8% = 86px
        val h = 2400 // 6% = 144px
        val base = UiRect(860, 100, 1000, 150)

        // Direct overlap
        assertTrue(ActionOutcomeVerifier.isNearBounds(base, UiRect(880, 110, 1020, 160), w, h))
        // Within tolerance (dx = 70 <= 86, dy = 100 <= 144)
        assertTrue(ActionOutcomeVerifier.isNearBounds(base, UiRect(700, 250, 790, 300), w, h))
        // Beyond horizontal tolerance (gap = 200 > 86)
        assertFalse(ActionOutcomeVerifier.isNearBounds(base, UiRect(500, 100, 660, 150), w, h))
        // Beyond vertical tolerance (gap = 250 > 144)
        assertFalse(ActionOutcomeVerifier.isNearBounds(base, UiRect(860, 400, 1000, 450), w, h))
        // Invalid empty rect
        assertFalse(ActionOutcomeVerifier.isNearBounds(base, UiRect(900, 120, 900, 150), w, h))
    }
}
