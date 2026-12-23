package com.qingping.app.engine

import com.qingping.app.engine.ocr.ButtonShapeEvidence
import com.qingping.app.engine.ocr.ButtonShapeKind
import com.qingping.app.engine.ocr.CandidateKind
import com.qingping.app.engine.ocr.OcrMatchDecision
import com.qingping.app.engine.ocr.OcrRect
import com.qingping.app.engine.ocr.OcrSamplingGate
import com.qingping.app.engine.ocr.OcrScreenContext
import com.qingping.app.engine.ocr.OcrSkipDecisionEngine
import com.qingping.app.engine.ocr.OcrTextBlock
import com.qingping.app.engine.ocr.ScheduleDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrFallbackEngineTest {

    private val engine = OcrSkipDecisionEngine()
    private val screenW = 1080
    private val screenH = 2400

    private fun strongShape(
        kind: ButtonShapeKind = ButtonShapeKind.PILL,
        containerBounds: OcrRect? = null,
        hasProgressRing: Boolean = false
    ) = ButtonShapeEvidence(
        shapeKind = kind,
        hasDistinctContainer = true,
        contrastRatio = 2.4f,
        interiorUniformity = 0.78f,
        edgeContinuity = 0.82f,
        containerBounds = containerBounds,
        hasProgressRing = hasProgressRing
    )

    private fun weakShape(kind: ButtonShapeKind = ButtonShapeKind.NONE) = ButtonShapeEvidence(
        shapeKind = kind,
        hasDistinctContainer = kind != ButtonShapeKind.NONE,
        contrastRatio = 1.15f,
        interiorUniformity = 0.30f,
        edgeContinuity = 0.25f
    )

    private fun context(
        blocks: List<OcrTextBlock>,
        shapes: Map<Int, ButtonShapeEvidence> = emptyMap(),
        hasAccessibilityAdEvidence: Boolean = false,
        isAdActivity: Boolean = false,
        hasProtectedAccessibilityNode: Boolean = false,
        width: Int = screenW,
        height: Int = screenH
    ) = OcrScreenContext(
        packageName = "com.example.splash",
        activityName = if (isAdActivity) "com.example.splash.SplashAdActivity" else "com.example.splash.MainActivity",
        screenWidth = width,
        screenHeight = height,
        textBlocks = blocks,
        shapeByBlockId = shapes,
        hasAccessibilityAdEvidence = hasAccessibilityAdEvidence,
        isAdActivity = isAdActivity,
        hasProtectedAccessibilityNode = hasProtectedAccessibilityNode
    )

    @Test
    fun selfDrawnSplashWithCountdownAndAdDisclosureTapsContainerCenter() {
        val textBounds = OcrRect(860, 100, 1000, 148)
        val containerBounds = OcrRect(830, 86, 1030, 162) // center = (930, 124)
        val decision = engine.evaluate(
            context(
                blocks = listOf(
                    OcrTextBlock(id = 1, text = "跳过 3s", bounds = textBounds),
                    OcrTextBlock(id = 2, text = "广告", bounds = OcrRect(48, 2240, 130, 2290))
                ),
                shapes = mapOf(1 to strongShape(ButtonShapeKind.PILL, containerBounds))
            )
        )

        assertTrue("Expected TapTarget, got $decision", decision is OcrMatchDecision.TapTarget)
        val tap = decision as OcrMatchDecision.TapTarget
        assertEquals(930, tap.tapX)
        assertEquals(124, tap.tapY)
        assertEquals(1, tap.matchedBlockId)
        assertEquals("OCR:倒计时跳过", tap.ruleLabel)
        assertTrue(tap.evidenceTags.contains("ocr_ad_disclosure"))
        assertTrue(tap.evidenceTags.contains("shape:pill"))
        assertTrue(tap.evidenceTags.contains("tap_container_center"))
    }

    @Test
    fun splitAdjacentCountdownAndSkipBlocksMergeAndTapWithMotionAdDisclosure() {
        val countdownBlock = OcrTextBlock(id = 10, text = "3s", bounds = OcrRect(840, 96, 896, 146))
        val skipBlock = OcrTextBlock(id = 11, text = "跳过", bounds = OcrRect(908, 94, 1002, 148))
        val motionBlock = OcrTextBlock(id = 12, text = "摇一摇跳转详情", bounds = OcrRect(320, 1980, 760, 2060))
        val containerBounds = OcrRect(820, 82, 1024, 160) // center = (922, 121)

        val candidates = engine.findSkipCandidates(
            textBlocks = listOf(countdownBlock, skipBlock, motionBlock),
            screenWidth = screenW,
            screenHeight = screenH
        )
        assertEquals(1, candidates.size)
        assertEquals(11, candidates.first().id)
        assertEquals(CandidateKind.SKIP_WITH_COUNTDOWN, candidates.first().kind)
        assertTrue(candidates.first().hasCountdown)
        assertEquals(OcrRect(840, 94, 1002, 148), candidates.first().bounds)

        val decision = engine.evaluate(
            context(
                blocks = listOf(countdownBlock, skipBlock, motionBlock),
                shapes = mapOf(11 to strongShape(ButtonShapeKind.PILL, containerBounds))
            )
        )
        assertTrue("Expected TapTarget, got $decision", decision is OcrMatchDecision.TapTarget)
        val tap = decision as OcrMatchDecision.TapTarget
        assertEquals(11, tap.matchedBlockId)
        assertEquals(922, tap.tapX)
        assertEquals(121, tap.tapY)
        assertEquals("OCR:倒计时跳过", tap.ruleLabel)
    }

    @Test
    fun splitCloseAndDigitMergeWithSeparator() {
        val closeBlock = OcrTextBlock(id = 20, text = "关闭", bounds = OcrRect(830, 100, 910, 148))
        val pipeBlock = OcrTextBlock(id = 21, text = "|", bounds = OcrRect(916, 104, 924, 144))
        val digitBlock = OcrTextBlock(id = 22, text = "3", bounds = OcrRect(932, 100, 968, 148))
        val disclosure = OcrTextBlock(id = 23, text = "已Wi-Fi预加载", bounds = OcrRect(48, 100, 280, 146))

        val candidates = engine.findSkipCandidates(
            textBlocks = listOf(closeBlock, pipeBlock, digitBlock, disclosure),
            screenWidth = screenW,
            screenHeight = screenH
        )
        assertEquals(1, candidates.size)
        assertEquals(20, candidates.first().id)
        assertEquals(CandidateKind.SKIP_WITH_COUNTDOWN, candidates.first().kind)

        val decision = engine.evaluate(
            context(
                blocks = listOf(closeBlock, pipeBlock, digitBlock, disclosure),
                shapes = mapOf(20 to strongShape(ButtonShapeKind.ROUNDED_RECT))
            )
        )
        assertTrue(decision is OcrMatchDecision.TapTarget)
        assertEquals("OCR:倒计时跳过", (decision as OcrMatchDecision.TapTarget).ruleLabel)
    }

    @Test
    fun bareCountdownTopRightCircleRequiresVisibleOcrAdDisclosureAndStrongShape() {
        val countdownBlock = OcrTextBlock(id = 1, text = "4s", bounds = OcrRect(930, 100, 1000, 160))
        val adBlock = OcrTextBlock(id = 2, text = "开屏广告", bounds = OcrRect(48, 2240, 210, 2290))
        val circleBounds = OcrRect(915, 85, 1015, 175)

        // Happy path: strong circle + top-right + visible OCR ad disclosure
        val ok = engine.evaluate(
            context(
                blocks = listOf(countdownBlock, adBlock),
                shapes = mapOf(1 to strongShape(ButtonShapeKind.CIRCLE, circleBounds))
            )
        )
        assertTrue("Expected TapTarget, got $ok", ok is OcrMatchDecision.TapTarget)
        assertEquals("OCR:倒计时", (ok as OcrMatchDecision.TapTarget).ruleLabel)
        assertEquals(circleBounds.centerX, ok.tapX)
        assertEquals(circleBounds.centerY, ok.tapY)

        // Missing visible OCR ad disclosure (even if isAdActivity & hasAccessibilityAdEvidence are true) -> NoAction
        val noDisclosure = engine.evaluate(
            context(
                blocks = listOf(countdownBlock),
                shapes = mapOf(1 to strongShape(ButtonShapeKind.CIRCLE, circleBounds)),
                isAdActivity = true,
                hasAccessibilityAdEvidence = true
            )
        )
        assertTrue(noDisclosure is OcrMatchDecision.NoAction)

        // Missing strong shape -> NoAction
        val noShape = engine.evaluate(
            context(
                blocks = listOf(countdownBlock, adBlock),
                shapes = mapOf(1 to weakShape(ButtonShapeKind.CIRCLE))
            )
        )
        assertTrue(noShape is OcrMatchDecision.NoAction)

        // Bare countdown in bottom-right corner is excluded
        val bottomRight = engine.evaluate(
            context(
                blocks = listOf(
                    OcrTextBlock(id = 3, text = "4s", bounds = OcrRect(920, 2050, 1000, 2110)),
                    adBlock
                ),
                shapes = mapOf(3 to strongShape(ButtonShapeKind.CIRCLE))
            )
        )
        assertTrue(bottomRight is OcrMatchDecision.NoAction)
    }

    @Test
    fun plainSkipRequiresAdEvidenceStrongShapeAndTopCorner() {
        val topRightSkip = OcrTextBlock(id = 1, text = "跳过", bounds = OcrRect(880, 100, 1000, 150))
        val adBadge = OcrTextBlock(id = 2, text = "广告", bounds = OcrRect(48, 2250, 128, 2295))

        // No ad evidence (e.g., onboarding / video screen) -> NoAction
        val noAd = engine.evaluate(
            context(
                blocks = listOf(topRightSkip),
                shapes = mapOf(1 to strongShape(ButtonShapeKind.PILL))
            )
        )
        assertTrue(noAd is OcrMatchDecision.NoAction)

        // Has ad evidence, but NO shape (NONE) -> NoAction
        val noneShape = engine.evaluate(
            context(
                blocks = listOf(topRightSkip, adBadge),
                shapes = mapOf(1 to ButtonShapeEvidence(shapeKind = ButtonShapeKind.NONE))
            )
        )
        assertTrue(noneShape is OcrMatchDecision.NoAction)

        // Has ad evidence, but low contrast shape -> NoAction
        val lowContrast = engine.evaluate(
            context(
                blocks = listOf(topRightSkip, adBadge),
                shapes = mapOf(1 to weakShape(ButtonShapeKind.PILL))
            )
        )
        assertTrue(lowContrast is OcrMatchDecision.NoAction)

        // Plain skip in bottom-right (not top corner) -> NoAction
        val bottomRightSkip = OcrTextBlock(id = 3, text = "跳过", bounds = OcrRect(880, 2040, 1000, 2090))
        val wrongZone = engine.evaluate(
            context(
                blocks = listOf(bottomRightSkip, adBadge),
                shapes = mapOf(3 to strongShape(ButtonShapeKind.PILL))
            )
        )
        assertTrue(wrongZone is OcrMatchDecision.NoAction)

        // Top corner + strong shape + ad disclosure -> TapTarget
        val ok = engine.evaluate(
            context(
                blocks = listOf(topRightSkip, adBadge),
                shapes = mapOf(1 to strongShape(ButtonShapeKind.PILL))
            )
        )
        assertTrue(ok is OcrMatchDecision.TapTarget)
        assertEquals("OCR:跳过", (ok as OcrMatchDecision.TapTarget).ruleLabel)
    }

    @Test
    fun explicitAdSkipRequiresAtLeastOneSupportingSignal() {
        val skipAd = OcrTextBlock(id = 1, text = "跳过广告", bounds = OcrRect(820, 100, 1010, 150))

        // Bare text with no shape, no countdown, no extra disclosure, not ad activity -> NoAction
        val bare = engine.evaluate(context(blocks = listOf(skipAd)))
        assertTrue(bare is OcrMatchDecision.NoAction)

        // With strong shape -> TapTarget
        val withShape = engine.evaluate(
            context(
                blocks = listOf(skipAd),
                shapes = mapOf(1 to strongShape(ButtonShapeKind.PILL))
            )
        )
        assertTrue(withShape is OcrMatchDecision.TapTarget)
        assertEquals("OCR:跳过广告", (withShape as OcrMatchDecision.TapTarget).ruleLabel)

        // With countdown inside text -> TapTarget
        val withCountdown = engine.evaluate(
            context(
                blocks = listOf(
                    OcrTextBlock(id = 2, text = "跳过广告 3s", bounds = OcrRect(800, 100, 1020, 150))
                )
            )
        )
        assertTrue(withCountdown is OcrMatchDecision.TapTarget)
        assertEquals("OCR:跳过广告", (withCountdown as OcrMatchDecision.TapTarget).ruleLabel)
    }

    @Test
    fun protectedPaymentPermissionLoginAndAccessibilityScreensAlwaysVeto() {
        val skipBlock = OcrTextBlock(id = 1, text = "跳过 3s", bounds = OcrRect(860, 100, 1010, 150))
        val adBlock = OcrTextBlock(id = 2, text = "广告", bounds = OcrRect(48, 2240, 128, 2290))
        val shapes = mapOf(1 to strongShape(ButtonShapeKind.PILL))

        val sensitiveLabels = listOf(
            "确认支付",
            "立即支付",
            "短信验证码",
            "授权登录",
            "仅在使用中允许",
            "始终允许",
            "不允许",
            "选择照片",
            "确认删除",
            "确认卸载"
        )
        for (sensitive in sensitiveLabels) {
            val decision = engine.evaluate(
                context(
                    blocks = listOf(
                        skipBlock,
                        adBlock,
                        OcrTextBlock(id = 3, text = sensitive, bounds = OcrRect(300, 1200, 780, 1280))
                    ),
                    shapes = shapes,
                    isAdActivity = true
                )
            )
            assertTrue("Expected veto for sensitive label '$sensitive', got $decision", decision is OcrMatchDecision.NoAction)
        }

        // Protected accessibility node veto
        val a11yVeto = engine.evaluate(
            context(
                blocks = listOf(skipBlock, adBlock),
                shapes = shapes,
                hasProtectedAccessibilityNode = true,
                isAdActivity = true
            )
        )
        assertTrue(a11yVeto is OcrMatchDecision.NoAction)
    }

    @Test
    fun vipAndCommercialProximityVetoesWhileDistantBottomCtaRemainsSafe() {
        val skipBlock = OcrTextBlock(id = 1, text = "跳过 3s", bounds = OcrRect(700, 100, 840, 150))
        val adBlock = OcrTextBlock(id = 2, text = "广告", bounds = OcrRect(48, 2240, 128, 2290))
        val mergedContainer = OcrRect(685, 86, 870, 164)
        val shapes = mapOf(1 to strongShape(ButtonShapeKind.PILL, mergedContainer))

        val dangerousNeighbors = listOf("VIP去广告", "开通会员", "免费领取", "立即购买")
        for (neighbor in dangerousNeighbors) {
            val overlappingBlock = OcrTextBlock(id = 3, text = neighbor, bounds = OcrRect(860, 100, 1030, 150))
            val decision = engine.evaluate(
                context(
                    blocks = listOf(skipBlock, adBlock, overlappingBlock),
                    shapes = shapes
                )
            )
            assertTrue("Expected overlap veto for '$neighbor', got $decision", decision is OcrMatchDecision.NoAction)
        }

        // Distant CTA at the bottom of a splash ad should NOT veto a top-right skip button
        val distantCta = OcrTextBlock(id = 4, text = "免费下载", bounds = OcrRect(340, 2100, 740, 2180))
        val safeDecision = engine.evaluate(
            context(
                blocks = listOf(skipBlock, adBlock, distantCta),
                shapes = shapes
            )
        )
        assertTrue("Expected TapTarget despite distant CTA, got $safeDecision", safeDecision is OcrMatchDecision.TapTarget)
    }

    @Test
    fun excludedPhrasesAndFragmentedExcludedPhrasesAreRejected() {
        val adBlock = OcrTextBlock(id = 99, text = "广告", bounds = OcrRect(48, 2240, 128, 2290))
        val excluded = listOf("跳过引导", "跳过登录", "VIP去广告", "跳过片头", "跳过此步", "跳过设置", "Skip 15s")

        for ((idx, text) in excluded.withIndex()) {
            val block = OcrTextBlock(id = idx + 1, text = text, bounds = OcrRect(780, 100, 1010, 150))
            val decision = engine.evaluate(
                context(
                    blocks = listOf(block, adBlock),
                    shapes = mapOf(block.id to strongShape(ButtonShapeKind.PILL))
                )
            )
            assertTrue("Expected NoAction for excluded '$text', got $decision", decision is OcrMatchDecision.NoAction)
        }

        // Split "跳过" + "引导" on the same row must also be rejected
        val splitSkip = OcrTextBlock(id = 50, text = "跳过", bounds = OcrRect(820, 100, 900, 150))
        val splitGuide = OcrTextBlock(id = 51, text = "引导", bounds = OcrRect(908, 100, 988, 150))
        val splitDecision = engine.evaluate(
            context(
                blocks = listOf(splitSkip, splitGuide, adBlock),
                shapes = mapOf(50 to strongShape(ButtonShapeKind.PILL))
            )
        )
        assertTrue(splitDecision is OcrMatchDecision.NoAction)
    }

    @Test
    fun oversizedMiddleOfScreenAndStatusBarBlocksAreRejected() {
        val adBlock = OcrTextBlock(id = 99, text = "广告", bounds = OcrRect(48, 2240, 128, 2290))

        // Oversized width (> 0.38 * 1080 = 410)
        val tooWide = OcrTextBlock(id = 1, text = "跳过 3s", bounds = OcrRect(560, 100, 1040, 150))
        assertTrue(
            engine.evaluate(
                context(
                    blocks = listOf(tooWide, adBlock),
                    shapes = mapOf(1 to strongShape(ButtonShapeKind.PILL))
                )
            ) is OcrMatchDecision.NoAction
        )

        // Middle of screen
        val middle = OcrTextBlock(id = 2, text = "跳过 3s", bounds = OcrRect(840, 1100, 1000, 1160))
        assertTrue(
            engine.evaluate(
                context(
                    blocks = listOf(middle, adBlock),
                    shapes = mapOf(2 to strongShape(ButtonShapeKind.PILL))
                )
            ) is OcrMatchDecision.NoAction
        )

        // Status bar area (top < 0.012 * 2400 = 28.8)
        val statusBar = OcrTextBlock(id = 3, text = "跳过 3s", bounds = OcrRect(840, 4, 1000, 48))
        assertTrue(
            engine.evaluate(
                context(
                    blocks = listOf(statusBar, adBlock),
                    shapes = mapOf(3 to strongShape(ButtonShapeKind.PILL))
                )
            ) is OcrMatchDecision.NoAction
        )
    }

    @Test
    fun multipleSpatiallySeparateSkipCandidatesTriggerAmbiguityVeto() {
        val topLeft = OcrTextBlock(id = 1, text = "跳过 3s", bounds = OcrRect(50, 100, 210, 150))
        val topRight = OcrTextBlock(id = 2, text = "跳过 3s", bounds = OcrRect(850, 100, 1010, 150))
        val adBlock = OcrTextBlock(id = 3, text = "广告", bounds = OcrRect(48, 2240, 128, 2290))

        val decision = engine.evaluate(
            context(
                blocks = listOf(topLeft, topRight, adBlock),
                shapes = mapOf(
                    1 to strongShape(ButtonShapeKind.PILL),
                    2 to strongShape(ButtonShapeKind.PILL)
                )
            )
        )
        assertTrue(decision is OcrMatchDecision.NoAction)
        assertEquals("ambiguous_multiple_candidates", (decision as OcrMatchDecision.NoAction).reason)
    }

    @Test
    fun samplingGateEnforcesSettleDelayIntervalMaxAttemptsAndWindowCutoff() {
        val gate = OcrSamplingGate()
        val pkg = "com.example.video"
        val sid = gate.onPackageEntered(pkg, elapsedNow = 1_000L)

        // Initial 350ms settle delay
        assertEquals(ScheduleDecision.DelayUntil(350L, sid), gate.evaluateSchedule(pkg, 1_000L))
        assertEquals(ScheduleDecision.DelayUntil(150L, sid), gate.evaluateSchedule(pkg, 1_200L))
        assertEquals(ScheduleDecision.CaptureNow(sid), gate.evaluateSchedule(pkg, 1_350L))

        // Attempt 1 starts -> in-flight blocks concurrent schedule
        assertTrue(gate.markCaptureStarted(sid, 1_350L))
        assertFalse(gate.markCaptureStarted(sid, 1_360L))
        assertTrue(gate.evaluateSchedule(pkg, 1_400L) is ScheduleDecision.Skip)
        assertTrue(gate.isSessionStillValid(sid, pkg, 1_550L))
        gate.markCaptureFinished(sid, succeededTap = false)

        // 1150ms interval after attempt 1 start (1350 + 1150 = 2500)
        assertEquals(ScheduleDecision.DelayUntil(900L, sid), gate.evaluateSchedule(pkg, 1_600L))
        assertEquals(ScheduleDecision.CaptureNow(sid), gate.evaluateSchedule(pkg, 2_500L))

        // Attempt 2
        assertTrue(gate.markCaptureStarted(sid, 2_500L))
        gate.markCaptureFinished(sid, succeededTap = false)

        // Attempt 3 (2500 + 1150 = 3650)
        assertEquals(ScheduleDecision.DelayUntil(1_150L, sid), gate.evaluateSchedule(pkg, 2_500L))
        assertEquals(ScheduleDecision.CaptureNow(sid), gate.evaluateSchedule(pkg, 3_650L))
        assertTrue(gate.markCaptureStarted(sid, 3_650L))
        gate.markCaptureFinished(sid, succeededTap = false)

        // Attempt 4 blocked by maxAttemptsPerWindow = 3
        val capped = gate.evaluateSchedule(pkg, 5_000L)
        assertTrue(capped is ScheduleDecision.Skip)
        assertEquals("max_attempts_reached", (capped as ScheduleDecision.Skip).reason)
        assertFalse(gate.markCaptureStarted(sid, 5_000L))

        // 7000ms window cutoff
        val sid2 = gate.onPackageEntered(pkg, elapsedNow = 10_000L)
        assertTrue(gate.isSessionStillValid(sid2, pkg, 16_999L))
        assertFalse(gate.isSessionStillValid(sid2, pkg, 17_000L))
        val expired = gate.evaluateSchedule(pkg, 17_000L)
        assertTrue(expired is ScheduleDecision.Skip)
        assertEquals("splash_window_expired", (expired as ScheduleDecision.Skip).reason)

        // Next interval exceeding 7000ms window is skipped rather than scheduling past cutoff
        assertTrue(gate.markCaptureStarted(sid2, 16_200L))
        gate.markCaptureFinished(sid2, succeededTap = false)
        val wouldOverflow = gate.evaluateSchedule(pkg, 16_500L)
        assertTrue(wouldOverflow is ScheduleDecision.Skip)
        assertEquals("splash_window_expired", (wouldOverflow as ScheduleDecision.Skip).reason)
    }

    @Test
    fun samplingGateImmediatelyInvalidatesOnPackageSwitchLayer1HitVetoAndStaleTapCheck() {
        val gate = OcrSamplingGate()
        val pkgA = "com.example.appA"
        val pkgB = "com.example.appB"

        // 1. Package switch invalidates old session immediately before tap
        val sid1 = gate.onPackageEntered(pkgA, elapsedNow = 1_000L)
        assertTrue(gate.markCaptureStarted(sid1, 1_400L))
        assertTrue(gate.isSessionStillValid(sid1, pkgA, 1_500L))
        val sid2 = gate.onPackageEntered(pkgB, elapsedNow = 1_550L)
        assertFalse(gate.isSessionStillValid(sid1, pkgA, 1_560L))
        assertFalse(gate.isSessionStillValid(sid1, pkgB, 1_560L))
        // Stale finish callback from sid1 must NOT mutate sid2
        gate.markCaptureFinished(sid1, succeededTap = true)
        assertFalse(gate.completedForSession)
        assertEquals(ScheduleDecision.DelayUntil(350L, sid2), gate.evaluateSchedule(pkgB, 1_550L))

        // 2. Layer 1 handled invalidates in-flight session and prevents further captures
        assertTrue(gate.markCaptureStarted(sid2, 1_900L))
        gate.onLayer1Handled()
        assertFalse(gate.isSessionStillValid(sid2, pkgB, 1_950L))
        val afterL1 = gate.evaluateSchedule(pkgB, 2_000L)
        assertTrue(afterL1 is ScheduleDecision.Skip)
        assertEquals("session_completed", (afterL1 as ScheduleDecision.Skip).reason)

        // 3. Layer 1 safety veto invalidates in-flight session and blocks retries
        val sid3 = gate.onPackageEntered(pkgA, elapsedNow = 5_000L)
        assertTrue(gate.markCaptureStarted(sid3, 5_400L))
        gate.onLayer1SafetyVeto()
        assertFalse(gate.isSessionStillValid(sid3, pkgA, 5_450L))
        val afterVeto = gate.evaluateSchedule(pkgA, 6_600L)
        assertTrue(afterVeto is ScheduleDecision.Skip)
        assertEquals("session_vetoed", (afterVeto as ScheduleDecision.Skip).reason)

        // 4. External invalidation (launcher / screen off / whitelist) + package mismatch check
        val sid4 = gate.onPackageEntered(pkgA, elapsedNow = 9_000L)
        assertFalse(gate.isSessionStillValid(sid4, pkgB, 9_500L))
        gate.onSessionInvalidated("launcher")
        assertFalse(gate.isSessionStillValid(sid4, pkgA, 9_500L))
        assertTrue(gate.evaluateSchedule(pkgA, 9_500L) is ScheduleDecision.Skip)

        // 5. Successful OCR tap completes session
        val sid5 = gate.onPackageEntered(pkgA, elapsedNow = 20_000L)
        assertTrue(gate.markCaptureStarted(sid5, 20_400L))
        gate.markCaptureFinished(sid5, succeededTap = true)
        val afterSuccess = gate.evaluateSchedule(pkgA, 22_000L)
        assertTrue(afterSuccess is ScheduleDecision.Skip)
        assertEquals("session_completed", (afterSuccess as ScheduleDecision.Skip).reason)
    }

    @Test
    fun hybridSplashAdAllowsOcrWhileProtectedOrAmbiguousTemplatesVeto() {
        val matcher = SkipRuleMatcher(
            SkipRuleConfig(
                version = 2,
                globalSkipKeywords = listOf("跳过", "跳过广告", "关闭广告", "Skip"),
                excludedSkipPhrases = listOf("跳过此步骤", "跳过登录"),
                jumpDialogHints = emptyList(),
                jumpDialogSafeTargetHints = emptyList(),
                jumpDialogCancelLabels = emptyList(),
                defaultSafeBridgePackages = emptySet(),
                appRulesByPackage = emptyMap()
            )
        )

        fun uiNode(
            index: Int,
            text: String,
            bounds: UiRect,
            clickable: Boolean = false,
            parentIndex: Int = -1
        ) = UiNodeSnapshot(
            index = index,
            viewId = null,
            text = text,
            contentDescription = null,
            className = "android.widget.TextView",
            bounds = bounds,
            isClickable = clickable,
            isVisibleToUser = true,
            isEnabled = true,
            parentIndex = parentIndex
        )

        // 1. Hybrid self-drawn splash ad: Accessibility exposes disclosure text ("互动广告" + "摇一摇跳转详情页")
        //    but NO Layer-1 skip button node -> MUST NOT veto Layer 2 OCR.
        val hybridNodes = listOf(
            uiNode(0, "互动广告", UiRect(40, 100, 220, 160)),
            uiNode(1, "摇一摇跳转详情页", UiRect(220, 1900, 860, 2020))
        )
        assertFalse(
            "Hybrid self-drawn ad with zero Layer-1 skip anchors should allow Layer 2 OCR",
            matcher.isSplashTemplateSafetyVetoed("com.example.hybrid", hybridNodes, screenW, screenH)
        )

        // 2. Protected action present -> MUST veto Layer 2 OCR.
        val protectedNodes = hybridNodes + uiNode(2, "确认支付", UiRect(300, 1400, 780, 1520), clickable = true)
        assertTrue(
            "Protected action must veto Layer 2 OCR",
            matcher.isSplashTemplateSafetyVetoed("com.example.hybrid", protectedNodes, screenW, screenH)
        )

        // 3. Disclosed splash template with overlapping clickable node on Layer-1 skip anchor -> MUST veto.
        val overlappingAnchorNodes = hybridNodes + listOf(
            uiNode(2, "跳过 3s", UiRect(820, 100, 1020, 170), clickable = true),
            uiNode(3, "广告详情", UiRect(800, 90, 1040, 200), clickable = true)
        )
        assertTrue(
            "Overlapping Layer-1 skip anchor must veto Layer 2 OCR",
            matcher.isSplashTemplateSafetyVetoed("com.example.hybrid", overlappingAnchorNodes, screenW, screenH)
        )

        // 4. Disclosed splash template with two separate Layer-1 skip anchors -> MUST veto.
        val ambiguousAnchorsNodes = hybridNodes + listOf(
            uiNode(2, "跳过 3s", UiRect(60, 180, 240, 250), clickable = true),
            uiNode(3, "跳过 3s", UiRect(820, 100, 1020, 170), clickable = true)
        )
        assertTrue(
            "Ambiguous multiple Layer-1 skip anchors must veto Layer 2 OCR",
            matcher.isSplashTemplateSafetyVetoed("com.example.hybrid", ambiguousAnchorsNodes, screenW, screenH)
        )

        // 5. Youdao dictionary with visible VIP control -> MUST always veto Layer 2 OCR.
        val youdaoVipNodes = listOf(
            uiNode(0, "跳过 3", UiRect(560, 100, 740, 170), clickable = true),
            uiNode(1, "VIP去广告", UiRect(760, 100, 1020, 170), clickable = true)
        )
        assertTrue(
            "Youdao VIP screen must remain strictly Layer-1 semantic-only",
            matcher.isSplashTemplateSafetyVetoed("com.youdao.dict", youdaoVipNodes, screenW, screenH)
        )
    }

    @Test
    fun antiAdSettingsPhrasesDoNotCountAsAdDisclosure() {
        val topRightSkip = OcrTextBlock(id = 1, text = "跳过", bounds = OcrRect(880, 100, 1000, 150))
        val settingsPhrases = listOf(
            "广告设置",
            "广告屏蔽",
            "广告管理",
            "关闭个性化广告",
            "个性化广告",
            "广告拦截"
        )
        for (phrase in settingsPhrases) {
            val decision = engine.evaluate(
                context(
                    blocks = listOf(
                        topRightSkip,
                        OcrTextBlock(id = 2, text = phrase, bounds = OcrRect(48, 300, 380, 360))
                    ),
                    shapes = mapOf(1 to strongShape(ButtonShapeKind.PILL))
                )
            )
            assertTrue("Expected NoAction for settings phrase '$phrase', got $decision", decision is OcrMatchDecision.NoAction)
            assertEquals("missing_ad_evidence", (decision as OcrMatchDecision.NoAction).reason)
        }
    }

    @Test
    fun darkOnDarkSkipWithCountdownAllowedInStrictTopCornerWithExplicitAdHeader() {
        // Real-world sample 02: dark pill blended into dark background, explicit ad header present
        val header = OcrTextBlock(id = 1, text = "互动广告 | 已Wi-Fi预加载", bounds = OcrRect(36, 98, 460, 148))
        val skip = OcrTextBlock(id = 2, text = "跳过 3", bounds = OcrRect(850, 98, 1010, 148))

        val decision = engine.evaluate(
            context(
                blocks = listOf(header, skip),
                shapes = mapOf(2 to weakShape(ButtonShapeKind.NONE))
            )
        )

        assertTrue("Expected TapTarget for dark-on-dark skip countdown, got $decision", decision is OcrMatchDecision.TapTarget)
        val tap = decision as OcrMatchDecision.TapTarget
        assertEquals(2, tap.matchedBlockId)
        assertEquals("OCR:倒计时跳过", tap.ruleLabel)
        assertTrue(tap.evidenceTags.contains("dark_or_blended_skip_countdown"))
        assertTrue(tap.evidenceTags.contains("ocr_ad_disclosure"))

        // Plain "跳过" without countdown must still NOT be relaxed on dark-on-dark
        val plainSkip = OcrTextBlock(id = 3, text = "跳过", bounds = OcrRect(860, 98, 1010, 148))
        val plainDecision = engine.evaluate(
            context(
                blocks = listOf(header, plainSkip),
                shapes = mapOf(3 to weakShape(ButtonShapeKind.NONE))
            )
        )
        assertTrue("Plain skip without shape must stay rejected", plainDecision is OcrMatchDecision.NoAction)
    }

    @Test
    fun bottomRightCountdownSkipMatchesThirdPartyDetailDisclosure() {
        // Real-world sample 07: bottom-right "2s 跳过" + "点击跳转至详情页或第三方应用"
        val skipText = OcrTextBlock(id = 1, text = "2s 跳过", bounds = OcrRect(830, 1960, 1000, 2015))
        val container = OcrRect(805, 1944, 1025, 2032)
        val disclosure = OcrTextBlock(id = 2, text = "点击跳转至详情页或第三方应用", bounds = OcrRect(180, 1780, 900, 1850))

        assertTrue(engine.hasStrongAdDisclosure(listOf(skipText, disclosure)))

        val decision = engine.evaluate(
            context(
                blocks = listOf(skipText, disclosure),
                shapes = mapOf(1 to strongShape(ButtonShapeKind.PILL, container))
            )
        )

        assertTrue("Expected TapTarget for bottom-right 2s 跳过, got $decision", decision is OcrMatchDecision.TapTarget)
        val tap = decision as OcrMatchDecision.TapTarget
        assertEquals(container.centerX, tap.tapX)
        assertEquals(container.centerY, tap.tapY)
        assertEquals("OCR:倒计时跳过", tap.ruleLabel)
    }

    @Test
    fun circularProgressRingBareDigitWithBottomSplashPromoCtaMatches() {
        // Real-world sample 08: top-right circular progress ring around "2" + bottom "立即了解课程>>"
        val digit = OcrTextBlock(id = 1, text = "2", bounds = OcrRect(920, 130, 952, 172))
        val circleContainer = OcrRect(880, 96, 992, 208) // width = 112px (~0.104 * 1080)
        val bottomCta = OcrTextBlock(id = 2, text = "立即了解课程>>", bounds = OcrRect(260, 1980, 820, 2070))

        val decision = engine.evaluate(
            context(
                blocks = listOf(digit, bottomCta),
                shapes = mapOf(1 to strongShape(ButtonShapeKind.CIRCLE, circleContainer, hasProgressRing = true))
            )
        )

        assertTrue("Expected TapTarget for circular progress-ring bare digit, got $decision", decision is OcrMatchDecision.TapTarget)
        val tap = decision as OcrMatchDecision.TapTarget
        assertEquals(circleContainer.centerX, tap.tapX)
        assertEquals(circleContainer.centerY, tap.tapY)
        assertEquals("OCR:倒计时", tap.ruleLabel)
        assertTrue(tap.evidenceTags.contains("progress_ring"))
        assertTrue(tap.evidenceTags.contains("splash_promo_cta"))
    }

    @Test
    fun tinyUnreadRedDotAndPlainBareDigitCircleWithoutAdEvidenceAreRejected() {
        val digit = OcrTextBlock(id = 1, text = "2", bounds = OcrRect(930, 130, 956, 168))

        // 1. Tiny unread red dot (< 0.06 * W = 64px, no progress ring, no bottom splash CTA)
        val tinyDot = OcrRect(918, 122, 968, 172) // width = 50px (~0.046 * 1080)
        val tinyDotDecision = engine.evaluate(
            context(
                blocks = listOf(digit),
                shapes = mapOf(1 to strongShape(ButtonShapeKind.CIRCLE, tinyDot, hasProgressRing = false))
            )
        )
        assertTrue("Tiny unread dot must be rejected, got $tinyDotDecision", tinyDotDecision is OcrMatchDecision.NoAction)

        // 2. Large plain circle "2" WITHOUT progress ring and WITHOUT ad evidence (even if CTA exists)
        val largeCircle = OcrRect(880, 96, 992, 208)
        val bottomCta = OcrTextBlock(id = 2, text = "立即了解课程>>", bounds = OcrRect(260, 1980, 820, 2070))
        val plainCircleDecision = engine.evaluate(
            context(
                blocks = listOf(digit, bottomCta),
                shapes = mapOf(1 to strongShape(ButtonShapeKind.CIRCLE, largeCircle, hasProgressRing = false))
            )
        )
        assertTrue(
            "Plain circle without progress ring or ad disclosure must be rejected, got $plainCircleDecision",
            plainCircleDecision is OcrMatchDecision.NoAction
        )

        // 3. Progress-ring circle on a normal app screen with tab bar must be rejected
        val tabBarDecision = engine.evaluate(
            context(
                blocks = listOf(
                    digit,
                    bottomCta,
                    OcrTextBlock(id = 3, text = "首页", bounds = OcrRect(80, 2240, 200, 2320)),
                    OcrTextBlock(id = 4, text = "我的", bounds = OcrRect(860, 2240, 980, 2320))
                ),
                shapes = mapOf(1 to strongShape(ButtonShapeKind.CIRCLE, largeCircle, hasProgressRing = true))
            )
        )
        assertTrue("Normal app tab bar must veto bare digit, got $tabBarDecision", tabBarDecision is OcrMatchDecision.NoAction)
    }

    @Test
    fun separateOneTapAdFreePillAllowsSkipWhileOverlappingOneTapAdFreePillVetoes() {
        // Real-world sample 09: separate "一键免广告" pill to the left of "跳过3s" pill with a visible gap
        val adFreePill = OcrTextBlock(id = 1, text = "一键免广告", bounds = OcrRect(600, 102, 804, 148))
        val skipText = OcrTextBlock(id = 2, text = "跳过3s", bounds = OcrRect(868, 102, 1002, 148))
        val skipContainer = OcrRect(844, 88, 1026, 162) // 40px gap from adFreePill.right (804)
        val adBadge = OcrTextBlock(id = 3, text = "广告", bounds = OcrRect(48, 2240, 128, 2290))

        // "一键免广告" alone must never count as ad disclosure or skip candidate
        assertFalse(engine.hasStrongAdDisclosure(listOf(adFreePill)))
        assertTrue(engine.findSkipCandidates(listOf(adFreePill), screenW, screenH).isEmpty())

        // Separate pills with visible gap -> TapTarget on "跳过3s" container center
        val separateDecision = engine.evaluate(
            context(
                blocks = listOf(adFreePill, skipText, adBadge),
                shapes = mapOf(2 to strongShape(ButtonShapeKind.PILL, skipContainer))
            )
        )
        assertTrue("Separate 一键免广告 pill must not veto 跳过3s, got $separateDecision", separateDecision is OcrMatchDecision.TapTarget)
        val tap = separateDecision as OcrMatchDecision.TapTarget
        assertEquals(2, tap.matchedBlockId)
        assertEquals(skipContainer.centerX, tap.tapX)
        assertEquals(skipContainer.centerY, tap.tapY)

        // Overlapping "一键免广告" touching/overlapping "跳过3s" container -> NoAction veto!
        val overlappingAdFree = OcrTextBlock(id = 4, text = "一键免广告", bounds = OcrRect(660, 102, 852, 148))
        val overlappingDecision = engine.evaluate(
            context(
                blocks = listOf(overlappingAdFree, skipText, adBadge),
                shapes = mapOf(2 to strongShape(ButtonShapeKind.PILL, skipContainer))
            )
        )
        assertTrue("Overlapping 一键免广告 must veto 跳过3s, got $overlappingDecision", overlappingDecision is OcrMatchDecision.NoAction)
        assertEquals("dangerous_adjacent_commercial_text", (overlappingDecision as OcrMatchDecision.NoAction).reason)
    }
}
