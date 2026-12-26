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
        height: Int = screenH,
        packageName: String = "com.example.splash",
        activityName: String? = if (isAdActivity) "com.example.splash.SplashAdActivity" else "com.example.splash.MainActivity"
    ) = OcrScreenContext(
        packageName = packageName,
        activityName = activityName,
        screenWidth = width,
        screenHeight = height,
        textBlocks = blocks,
        shapeByBlockId = shapes,
        hasAccessibilityAdEvidence = hasAccessibilityAdEvidence,
        isAdActivity = isAdActivity,
        hasProtectedAccessibilityNode = hasProtectedAccessibilityNode
    )

    @Test
    fun standaloneAndEmbeddedAdEvidenceOnlyUnlockAnIndependentSkipButton() {
        val button = OcrTextBlock(1, "跳过", OcrRect(880, 110, 1010, 170))
        for (label in listOf("翻转手机", "互动广告", "已Wi-Fi预加载", "已wi-fi预加载", "已WiFi预加载", "已wifi预加载")) {
            val cues = listOf(
                OcrTextBlock(2, label, OcrRect(48, 108, 372, 170)),
                OcrTextBlock(2, "本期特别呈现｜${label}，更多惊喜等你探索", OcrRect(60, 550, 1020, 610))
            )
            for (cue in cues) {
                assertTrue(cue.text, engine.hasStrongAdDisclosure(listOf(cue)))
                assertTrue(cue.text, engine.evaluate(context(listOf(cue))) is OcrMatchDecision.NoAction)
                val screen = context(listOf(button, cue), mapOf(1 to strongShape()))
                val result = engine.diagnose(screen)
                assertEquals(cue.text, setOf(cue.id), result.matchedAdEvidenceBlockIds)
                assertEquals(cue.text, button.id, (result.decision as OcrMatchDecision.TapTarget).matchedBlockId)
                val excluded = cue.copy(text = "免广告" + cue.text)
                assertTrue(cue.text, engine.evaluate(screen.copy(textBlocks = listOf(button, excluded))) is OcrMatchDecision.NoAction)
            }
        }
    }

    @Test
    fun mergedDisclosureAndSkipUseOnlyTheButtonElementForTapping() {
        val ad = OcrTextBlock(1, "互动广告1已Wi-Fi预加載", OcrRect(342, 104, 540, 127))
        val button = OcrTextBlock(2, "跳过", OcrRect(577, 104, 623, 127))
        val line = OcrTextBlock(1, "${ad.text} 跳过", ad.bounds.union(button.bounds))
        val blocks = engine.groupSplashLine(line, listOf(ad, button))
        assertEquals(listOf(ad, button), blocks)
        val duplicate = button.copy(id = 3, bounds = OcrRect(578, 105, 623, 127))
        val screen = context(blocks + duplicate, mapOf(2 to strongShape()), width = 665, height = 1440)
        val result = engine.diagnose(screen)
        assertEquals(setOf(ad.id), result.matchedAdEvidenceBlockIds)
        assertEquals(1, engine.findSkipCandidates(screen.textBlocks, 665, 1440).size)
        val tap = result.decision as OcrMatchDecision.TapTarget
        assertTrue(button.bounds.containsPoint(tap.tapX, tap.tapY))
    }

    @Test
    fun spacedButtonAndCornerRetryResolveToOneTightTarget() {
        val full = OcrTextBlock(1, "跳 过", OcrRect(577, 104, 623, 127))
        val crop = OcrTextBlock(2, "跳过", OcrRect(557, 101, 633, 129))
        assertEquals(full.bounds, engine.findSkipCandidates(listOf(full), 665, 1440).single().bounds)
        val candidates = engine.findSkipCandidates(listOf(crop, full), 665, 1440)
        assertEquals(full.bounds, candidates.single().bounds)
    }

    @Test
    fun tighterDuplicateDoesNotHideCommercialOverlapOnTheWiderBox() {
        val blocks = listOf(
            OcrTextBlock(1, "跳过", OcrRect(840, 100, 990, 150)),
            OcrTextBlock(2, "跳过", OcrRect(900, 102, 990, 148)),
            OcrTextBlock(3, "立即领券", OcrRect(610, 100, 850, 150))
        )
        val screen = context(blocks, mapOf(2 to strongShape()), hasAccessibilityAdEvidence = true)
        assertEquals(OcrMatchDecision.NoAction("dangerous_adjacent_commercial_text"), engine.evaluate(screen))
    }

    @Test
    fun ambiguousOrUnsafeLinesKeepTheOriginalContext() {
        fun unchanged(left: String, right: String, bounds: OcrRect) {
            val line = OcrTextBlock(1, "$left $right", OcrRect(342, 104, 623, 127))
            val elements = listOf(OcrTextBlock(1, left, OcrRect(342, 104, 540, 127)), OcrTextBlock(2, right, bounds))
            val blocks = engine.groupSplashLine(line, elements)
            assertEquals(listOf(line), blocks)
            assertTrue(engine.findSkipCandidates(blocks, 665, 1440).isEmpty())
        }
        val separate = OcrRect(577, 104, 623, 127)
        for (prefix in listOf("互动广告不可", "开通VIP", "互动广告免广告", "互动广告确认支付", "普通教程")) {
            unchanged(prefix, "跳过", separate)
        }
        unchanged("跳过", "登录", separate)
        unchanged("互动广告", "跳过", OcrRect(543, 104, 590, 127))
        unchanged("互动广告", "跳过", OcrRect(577, 125, 623, 147))
        unchanged("互动广告", "跳过", OcrRect(0, 0, 0, 0))
    }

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
    fun transientEditInvalidatesOldFramesButPreservesBudgetAndSafetyVeto() {
        val gate = OcrSamplingGate(maxAttemptsPerWindow = 2)
        val pkg = "com.tencent.qqlive"
        val old = gate.onPackageEntered(pkg, 1000)
        assertTrue(gate.markCaptureStarted(old, 1350))
        val paused = checkNotNull(gate.pauseForRecheck(pkg, 1400))
        assertFalse(gate.isSessionStillValid(old, pkg, 1500))
        assertEquals(null, gate.pauseForRecheck(pkg, 1600))
        assertTrue(gate.evaluateSchedule(pkg, 1700) is ScheduleDecision.Skip)
        assertFalse(gate.resumeAfterSafeScan("other", 1800))
        assertTrue(gate.resumeAfterSafeScan(pkg, 1850))
        gate.markCaptureFinished(old, succeededTap = true)
        assertEquals(ScheduleDecision.DelayUntil(650, paused), gate.evaluateSchedule(pkg, 1850))
        assertTrue(gate.markCaptureStarted(paused, 2500))
        gate.markCaptureFinished(paused, false)
        assertEquals(ScheduleDecision.Skip("max_attempts_reached"), gate.evaluateSchedule(pkg, 4000))
        gate.onPackageEntered(pkg, 5000)
        gate.pauseForRecheck(pkg, 5100)
        assertFalse(gate.resumeAfterSafeScan(pkg, 14500))
        gate.onPackageEntered(pkg, 15000)
        gate.pauseForRecheck(pkg, 15100)
        gate.onLayer1SafetyVeto()
        assertFalse(gate.resumeAfterSafeScan(pkg, 15500))
        assertTrue(gate.evaluateSchedule(pkg, 15500) is ScheduleDecision.Skip)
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

        // Attempt 4 (3650 + 1150 = 4800) & Attempt 5 (4800 + 1150 = 5950), uniform 1150ms interval
        assertEquals(ScheduleDecision.DelayUntil(1_150L, sid), gate.evaluateSchedule(pkg, 3_650L))
        assertEquals(ScheduleDecision.CaptureNow(sid), gate.evaluateSchedule(pkg, 4_800L))
        assertTrue(gate.markCaptureStarted(sid, 4_800L))
        gate.markCaptureFinished(sid, succeededTap = false)

        assertEquals(ScheduleDecision.DelayUntil(1_150L, sid), gate.evaluateSchedule(pkg, 4_800L))
        assertEquals(ScheduleDecision.CaptureNow(sid), gate.evaluateSchedule(pkg, 5_950L))
        assertTrue(gate.markCaptureStarted(sid, 5_950L))
        gate.markCaptureFinished(sid, succeededTap = false)

        // Attempt 6 blocked by maxAttemptsPerWindow = 5
        val capped = gate.evaluateSchedule(pkg, 7_100L)
        assertTrue(capped is ScheduleDecision.Skip)
        assertEquals("max_attempts_reached", (capped as ScheduleDecision.Skip).reason)
        assertFalse(gate.markCaptureStarted(sid, 7_100L))

        // 9500ms window cutoff
        val sid2 = gate.onPackageEntered(pkg, elapsedNow = 10_000L)
        assertTrue(gate.isSessionStillValid(sid2, pkg, 19_499L))
        assertFalse(gate.isSessionStillValid(sid2, pkg, 19_500L))
        val expired = gate.evaluateSchedule(pkg, 19_500L)
        assertTrue(expired is ScheduleDecision.Skip)
        assertEquals("splash_window_expired", (expired as ScheduleDecision.Skip).reason)

        // Next interval exceeding 9500ms window is skipped rather than scheduling past cutoff
        assertTrue(gate.markCaptureStarted(sid2, 18_700L))
        gate.markCaptureFinished(sid2, succeededTap = false)
        val wouldOverflow = gate.evaluateSchedule(pkg, 19_000L)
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

    @Test
    fun youdaoHybridBottomRightOutlinedPillAndMalaysiaShakeAdMatchWithoutTouchingVip() {
        // Ad A: Youdao Dictionary — top-right "VIP去广告>", lower-center "向上滑动" + "前往详情页面或第三方应用",
        // bottom-right white pill with gray border "3 跳过"
        val vipBlock = OcrTextBlock(id = 1, text = "VIP去广告>", bounds = OcrRect(790, 100, 1030, 155))
        val swipeBlock = OcrTextBlock(id = 2, text = "向上滑动", bounds = OcrRect(420, 1730, 660, 1785))
        val destBlock = OcrTextBlock(id = 3, text = "前往详情页面或第三方应用", bounds = OcrRect(210, 1805, 870, 1860))
        val brandBlock = OcrTextBlock(id = 4, text = "网易有道词典", bounds = OcrRect(360, 2120, 720, 2185))
        val skipText = OcrTextBlock(id = 5, text = "3 跳过", bounds = OcrRect(860, 2125, 995, 2175))
        val skipContainer = OcrRect(835, 2110, 1020, 2190)

        assertTrue(engine.hasStrongAdDisclosure(listOf(vipBlock, swipeBlock, destBlock, brandBlock, skipText)))

        val youdaoDecision = engine.evaluate(
            context(
                blocks = listOf(vipBlock, swipeBlock, destBlock, brandBlock, skipText),
                shapes = mapOf(5 to strongShape(ButtonShapeKind.PILL, skipContainer))
            )
        )
        assertTrue("Expected TapTarget for Youdao bottom-right 3 跳过, got $youdaoDecision", youdaoDecision is OcrMatchDecision.TapTarget)
        val youdaoTap = youdaoDecision as OcrMatchDecision.TapTarget
        assertEquals(5, youdaoTap.matchedBlockId)
        assertEquals(skipContainer.centerX, youdaoTap.tapX)
        assertEquals(skipContainer.centerY, youdaoTap.tapY)

        // VIP alone must never be clicked
        val vipOnlyDecision = engine.evaluate(
            context(
                blocks = listOf(vipBlock, swipeBlock, destBlock, brandBlock),
                shapes = mapOf(1 to strongShape(ButtonShapeKind.PILL, OcrRect(780, 90, 1040, 165)))
            )
        )
        assertTrue("VIP去广告 must never be tapped, got $vipOnlyDecision", vipOnlyDecision is OcrMatchDecision.NoAction)

        // Ad C: Malaysia Airlines — top-right "VIP去广告>", lower-center "摇动手机" + "前往详情页面或第三方应用",
        // bottom-right dark navy pill "2 跳过" (works with strong pill AND dark/blended fallback)
        val shakeBlock = OcrTextBlock(id = 10, text = "摇动手机", bounds = OcrRect(420, 1730, 660, 1785))
        val malaysiaSkip = OcrTextBlock(id = 11, text = "2 跳过", bounds = OcrRect(860, 2120, 995, 2170))
        val malaysiaBlocks = listOf(vipBlock, shakeBlock, destBlock, malaysiaSkip)

        val malaysiaStrong = engine.evaluate(
            context(
                blocks = malaysiaBlocks,
                shapes = mapOf(11 to strongShape(ButtonShapeKind.PILL, OcrRect(835, 2105, 1020, 2185)))
            )
        )
        assertTrue("Expected TapTarget for Malaysia ad with strong pill, got $malaysiaStrong", malaysiaStrong is OcrMatchDecision.TapTarget)
        assertEquals(11, (malaysiaStrong as OcrMatchDecision.TapTarget).matchedBlockId)

        val malaysiaBlended = engine.evaluate(
            context(
                blocks = malaysiaBlocks,
                shapes = mapOf(11 to weakShape(ButtonShapeKind.NONE))
            )
        )
        assertTrue("Expected TapTarget for Malaysia dark/blended pill, got $malaysiaBlended", malaysiaBlended is OcrMatchDecision.TapTarget)
        assertTrue((malaysiaBlended as OcrMatchDecision.TapTarget).evidenceTags.contains("dark_or_blended_skip_countdown"))
    }

    @Test
    fun bilibiliBottomRightDarkBlendedSkipMatchesWithLowerHalfSwipeUpAndRejectsWithTabs() {
        // Ad B: Bilibili — lower-center "向上滑动" + "上B站看跨年晚会", bottom-left "bilibili",
        // bottom-right dark translucent pill "跳过 5" blended onto dark background (weak shape)
        val swipeUp = OcrTextBlock(id = 1, text = "向上滑动", bounds = OcrRect(420, 1740, 660, 1795))
        val subtitle = OcrTextBlock(id = 2, text = "上B站看跨年晚会", bounds = OcrRect(290, 1815, 790, 1875))
        val brand = OcrTextBlock(id = 3, text = "bilibili", bounds = OcrRect(48, 2120, 240, 2185))
        val skip = OcrTextBlock(id = 4, text = "跳过 5", bounds = OcrRect(855, 2120, 1005, 2175))

        val decision = engine.evaluate(
            context(
                blocks = listOf(swipeUp, subtitle, brand, skip),
                shapes = mapOf(4 to weakShape(ButtonShapeKind.NONE))
            )
        )
        assertTrue("Expected TapTarget for Bilibili dark blended bottom-right 跳过 5, got $decision", decision is OcrMatchDecision.TapTarget)
        val tap = decision as OcrMatchDecision.TapTarget
        assertEquals(4, tap.matchedBlockId)
        assertTrue(tap.evidenceTags.contains("dark_or_blended_skip_countdown"))
        assertTrue(tap.evidenceTags.contains("ocr_ad_disclosure"))

        // With normal app tab bar ("首页"/"我的") -> lower-half "向上滑动" must NOT trigger
        val withTabs = engine.evaluate(
            context(
                blocks = listOf(
                    swipeUp,
                    subtitle,
                    skip,
                    OcrTextBlock(id = 5, text = "首页", bounds = OcrRect(60, 2240, 180, 2320)),
                    OcrTextBlock(id = 6, text = "我的", bounds = OcrRect(880, 2240, 1000, 2320))
                ),
                shapes = mapOf(4 to weakShape(ButtonShapeKind.NONE))
            )
        )
        assertTrue("Normal app tab bar must veto lower-half swipe-up disclosure, got $withTabs", withTabs is OcrMatchDecision.NoAction)
    }

    @Test
    fun swipeUpOcrConfusableMatchesSplashSkipAndStillRejectsWithNormalAppTabs() {
        // Real-world ML Kit OCR misread of "向上滑动" -> "向上灣动" (Bilibili) and "向上涓动" (Youdao)
        val swipeUpConfusable = OcrTextBlock(id = 1, text = "向上灣动", bounds = OcrRect(420, 1740, 660, 1795))
        val subtitle = OcrTextBlock(id = 2, text = "上B站看跨年晚会", bounds = OcrRect(290, 1815, 790, 1875))
        val skip = OcrTextBlock(id = 3, text = "跳过5", bounds = OcrRect(855, 2120, 1005, 2175))

        val decision = engine.evaluate(
            context(
                blocks = listOf(swipeUpConfusable, subtitle, skip),
                shapes = mapOf(3 to weakShape(ButtonShapeKind.NONE))
            )
        )
        assertTrue(
            "Expected TapTarget for OCR confusable 向上灣动 + 跳过5, got $decision",
            decision is OcrMatchDecision.TapTarget
        )
        val tap = decision as OcrMatchDecision.TapTarget
        assertEquals(3, tap.matchedBlockId)
        assertTrue(tap.evidenceTags.contains("ocr_ad_disclosure"))

        // Same confusable paired with a normal app tab bar ("首页", "消息", "我的") -> NoAction
        val withTabs = engine.evaluate(
            context(
                blocks = listOf(
                    swipeUpConfusable,
                    subtitle,
                    skip,
                    OcrTextBlock(id = 4, text = "首页", bounds = OcrRect(60, 2240, 180, 2320)),
                    OcrTextBlock(id = 5, text = "消息", bounds = OcrRect(460, 2240, 580, 2320)),
                    OcrTextBlock(id = 6, text = "我的", bounds = OcrRect(880, 2240, 1000, 2320))
                ),
                shapes = mapOf(3 to weakShape(ButtonShapeKind.NONE))
            )
        )
        assertTrue(
            "Normal app tab bar must veto OCR confusable 向上灣动, got $withTabs",
            withTabs is OcrMatchDecision.NoAction
        )

        // Motion + destination pair with OCR confusable "向上涓动" (Youdao) -> TapTarget
        val youdaoSwipeConfusable = OcrTextBlock(id = 7, text = "向上涓动", bounds = OcrRect(420, 1730, 660, 1785))
        val youdaoDest = OcrTextBlock(id = 8, text = "前往详情页", bounds = OcrRect(360, 1805, 720, 1860))
        val youdaoSkip = OcrTextBlock(id = 9, text = "3 跳过", bounds = OcrRect(860, 2125, 995, 2175))
        val youdaoDecision = engine.evaluate(
            context(
                blocks = listOf(youdaoSwipeConfusable, youdaoDest, youdaoSkip),
                shapes = mapOf(9 to strongShape(ButtonShapeKind.PILL, OcrRect(835, 2110, 1020, 2190)))
            )
        )
        assertTrue(
            "Expected TapTarget for OCR confusable 向上涓动 + 前往详情页, got $youdaoDecision",
            youdaoDecision is OcrMatchDecision.TapTarget
        )
    }

    @Test
    fun chinaTelecomSelfPromoCountdownPillMatchesWhileNormalTabsPlainSkipAndWeakShapeReject() {
        // Ad D: China Telecom 光耀网龄 — top-right "分享", lower-center "立即参与", bottom-right strong pill "跳过 2s"
        val share = OcrTextBlock(id = 1, text = "分享", bounds = OcrRect(920, 105, 1015, 160))
        val title = OcrTextBlock(id = 2, text = "光耀网龄", bounds = OcrRect(340, 620, 740, 720))
        val cta = OcrTextBlock(id = 3, text = "立即参与", bounds = OcrRect(330, 1620, 750, 1710))
        val skip = OcrTextBlock(id = 4, text = "跳过 2s", bounds = OcrRect(845, 2120, 1010, 2175))
        val container = OcrRect(820, 2105, 1030, 2190)

        val decision = engine.evaluate(
            context(
                blocks = listOf(share, title, cta, skip),
                shapes = mapOf(4 to strongShape(ButtonShapeKind.PILL, container))
            )
        )
        assertTrue("Expected TapTarget for China Telecom self-promo 跳过 2s, got $decision", decision is OcrMatchDecision.TapTarget)
        val tap = decision as OcrMatchDecision.TapTarget
        assertEquals(4, tap.matchedBlockId)
        assertEquals(container.centerX, tap.tapX)
        assertEquals(container.centerY, tap.tapY)
        assertTrue(tap.evidenceTags.contains("splash_promo_cta"))

        // Normal app with "立即参与" + bottom tab bar ("首页"/"消息"/"我的") -> NoAction
        val normalAppDecision = engine.evaluate(
            context(
                blocks = listOf(
                    share,
                    cta,
                    skip,
                    OcrTextBlock(id = 5, text = "首页", bounds = OcrRect(50, 2240, 170, 2320)),
                    OcrTextBlock(id = 6, text = "消息", bounds = OcrRect(450, 2240, 570, 2320)),
                    OcrTextBlock(id = 7, text = "我的", bounds = OcrRect(880, 2240, 1000, 2320))
                ),
                shapes = mapOf(4 to strongShape(ButtonShapeKind.PILL, container))
            )
        )
        assertTrue("Normal app tab bar must veto self-promo countdown skip, got $normalAppDecision", normalAppDecision is OcrMatchDecision.NoAction)

        // Plain "跳过" without countdown + "立即参与" -> NoAction
        val plainSkip = OcrTextBlock(id = 8, text = "跳过", bounds = OcrRect(880, 105, 1010, 160))
        val plainSkipDecision = engine.evaluate(
            context(
                blocks = listOf(title, cta, plainSkip),
                shapes = mapOf(8 to strongShape(ButtonShapeKind.PILL, OcrRect(855, 90, 1030, 175)))
            )
        )
        assertTrue("Plain 跳过 without countdown must NOT match self-promo CTA, got $plainSkipDecision", plainSkipDecision is OcrMatchDecision.NoAction)

        // Self-promo "跳过 2s" WITHOUT strong button shape -> NoAction
        val weakShapeDecision = engine.evaluate(
            context(
                blocks = listOf(share, title, cta, skip),
                shapes = mapOf(4 to weakShape(ButtonShapeKind.NONE))
            )
        )
        assertTrue("Self-promo countdown skip without strong shape must reject, got $weakShapeDecision", weakShapeDecision is OcrMatchDecision.NoAction)
    }

    @Test
    fun cainiaoBlendedLightPlainSkipMatchesOnAdActivityOrDualMotionDisclosureAndStillVetoesNormalUi() {
        // Real-world Cainiao AdsActivity sample: top-right white circle "跳过" blended over white background text,
        // bottom-left "广告", lower-center "扭一扭或点击了解更多"
        val skip = OcrTextBlock(id = 1, text = "跳过", bounds = OcrRect(938, 130, 1038, 200))
        val adBadge = OcrTextBlock(id = 2, text = "广告", bounds = OcrRect(58, 1940, 146, 1985))
        val twistPrompt = OcrTextBlock(id = 3, text = "扭一扭或点击了解更多", bounds = OcrRect(320, 1750, 760, 1815))

        // 1. Dedicated AdActivity + OCR ad badge (even if motion prompt was missed) -> TapTarget
        val onAdActivity = engine.evaluate(
            context(
                blocks = listOf(skip, adBadge),
                shapes = mapOf(1 to weakShape(ButtonShapeKind.NONE)),
                isAdActivity = true
            )
        )
        assertTrue("Expected TapTarget on AdsActivity blended plain skip, got $onAdActivity", onAdActivity is OcrMatchDecision.TapTarget)
        assertTrue((onAdActivity as OcrMatchDecision.TapTarget).evidenceTags.contains("blended_plain_skip"))

        // 2. Non-AdActivity splash with BOTH explicit ad badge AND "扭一扭或点击了解更多" -> TapTarget
        val dualDisclosure = engine.evaluate(
            context(
                blocks = listOf(skip, adBadge, twistPrompt),
                shapes = mapOf(1 to weakShape(ButtonShapeKind.NONE)),
                isAdActivity = false
            )
        )
        assertTrue("Expected TapTarget with dual badge+twist disclosure, got $dualDisclosure", dualDisclosure is OcrMatchDecision.TapTarget)
        assertTrue((dualDisclosure as OcrMatchDecision.TapTarget).evidenceTags.contains("blended_plain_skip"))

        // 3. Normal app tab bar must still veto blended plain skip even on AdActivity
        val withTabs = engine.evaluate(
            context(
                blocks = listOf(
                    skip,
                    adBadge,
                    twistPrompt,
                    OcrTextBlock(id = 4, text = "首页", bounds = OcrRect(60, 2240, 180, 2320)),
                    OcrTextBlock(id = 5, text = "我的", bounds = OcrRect(880, 2240, 1000, 2320))
                ),
                shapes = mapOf(1 to weakShape(ButtonShapeKind.NONE)),
                isAdActivity = true
            )
        )
        assertTrue("Normal app nav must veto blended plain skip, got $withTabs", withTabs is OcrMatchDecision.NoAction)

        // 4. Plain "跳过" outside strict top corner (e.g. bottom-right) must still reject
        val bottomRightSkip = OcrTextBlock(id = 6, text = "跳过", bounds = OcrRect(900, 2060, 1010, 2120))
        val wrongCorner = engine.evaluate(
            context(
                blocks = listOf(bottomRightSkip, adBadge, twistPrompt),
                shapes = mapOf(6 to weakShape(ButtonShapeKind.NONE)),
                isAdActivity = true
            )
        )
        assertTrue("Bottom-right blended plain skip must reject, got $wrongCorner", wrongCorner is OcrMatchDecision.NoAction)
    }

    @Test
    fun yiyangxingTopCenterOutlinedSkipMatchesAndStillVetoesNormalNavAndBareDigits() {
        // Real-world Yiyangxing (com.zhcx.realtimebus / StartUpPagerActivity) sample:
        // top-center circular outlined "跳过", top-right "立即获取", bottom-left "广告",
        // bottom-center "跳转详情页或第三方应用", center "向上滑一滑跳转"
        val topCenterSkip = OcrTextBlock(id = 1, text = "跳过", bounds = OcrRect(512, 118, 598, 172))
        val circleContainer = OcrRect(496, 98, 614, 214)
        val topRightCta = OcrTextBlock(id = 2, text = "立即获取", bounds = OcrRect(800, 106, 1048, 186))
        val adBadge = OcrTextBlock(id = 3, text = "广告", bounds = OcrRect(104, 2248, 165, 2285))
        val jumpDest = OcrTextBlock(id = 4, text = "跳转详情页或第三方应用", bounds = OcrRect(320, 2330, 760, 2380))

        // 1. Outlined circular button + explicit ad disclosure -> TapTarget at circle center
        val withCircle = engine.evaluate(
            context(
                blocks = listOf(topCenterSkip, topRightCta, adBadge, jumpDest),
                shapes = mapOf(1 to strongShape(ButtonShapeKind.CIRCLE, circleContainer)),
                packageName = "com.zhcx.realtimebus",
                activityName = "com.zhcx.realtimebus.StartUpPagerActivity"
            )
        )
        assertTrue("Expected TapTarget for top-center circular 跳过, got $withCircle", withCircle is OcrMatchDecision.TapTarget)
        val tap = withCircle as OcrMatchDecision.TapTarget
        assertEquals(circleContainer.centerX, tap.tapX)
        assertEquals(circleContainer.centerY, tap.tapY)
        assertTrue(tap.evidenceTags.contains("top_center_splash_skip"))

        // 2. Thin outline missed by shape analyzer -> dual badge ("广告") + jump dest ("跳转详情页或第三方应用") still matches
        val blendedFallback = engine.evaluate(
            context(
                blocks = listOf(topCenterSkip, topRightCta, adBadge, jumpDest),
                shapes = mapOf(1 to weakShape(ButtonShapeKind.NONE)),
                packageName = "com.zhcx.realtimebus",
                activityName = "com.zhcx.realtimebus.StartUpPagerActivity"
            )
        )
        assertTrue("Expected TapTarget for top-center dual-disclosure fallback, got $blendedFallback", blendedFallback is OcrMatchDecision.TapTarget)
        assertTrue((blendedFallback as OcrMatchDecision.TapTarget).evidenceTags.contains("blended_plain_skip"))

        // 3. Normal app tab bar must veto top-center "跳过"
        val withNormalTabs = engine.evaluate(
            context(
                blocks = listOf(
                    topCenterSkip,
                    adBadge,
                    jumpDest,
                    OcrTextBlock(id = 5, text = "首页", bounds = OcrRect(60, 2240, 180, 2320)),
                    OcrTextBlock(id = 6, text = "我的", bounds = OcrRect(880, 2240, 1000, 2320))
                ),
                shapes = mapOf(1 to strongShape(ButtonShapeKind.CIRCLE, circleContainer))
            )
        )
        assertTrue("Normal app nav must veto top-center skip, got $withNormalTabs", withNormalTabs is OcrMatchDecision.NoAction)

        // 4. Bare countdown digit at top-center must remain rejected
        val bareDigitCenter = OcrTextBlock(id = 7, text = "3s", bounds = OcrRect(520, 118, 590, 172))
        val bareReject = engine.evaluate(
            context(
                blocks = listOf(bareDigitCenter, adBadge, jumpDest),
                shapes = mapOf(7 to strongShape(ButtonShapeKind.CIRCLE, circleContainer))
            )
        )
        assertTrue("Top-center bare countdown must stay rejected, got $bareReject", bareReject is OcrMatchDecision.NoAction)
    }

    @Test
    fun vipshopDedicatedSplashActivityMatchesBrandCountdownAndPromoWhileOnboardingAndMainStaySafe() {
        val skipCountdown = OcrTextBlock(id = 1, text = "跳过 3", bounds = OcrRect(860, 106, 1010, 158))
        val container = OcrRect(835, 92, 1030, 172)

        // 1. Dedicated splash/loading activity (Vipshop LodingActivity) + strong countdown skip pill -> TapTarget
        val vipshopCountdown = engine.evaluate(
            context(
                blocks = listOf(skipCountdown, OcrTextBlock(id = 2, text = "唯品会", bounds = OcrRect(420, 2050, 660, 2120))),
                shapes = mapOf(1 to strongShape(ButtonShapeKind.PILL, container)),
                packageName = "com.achievo.vipshop",
                activityName = "com.achievo.vipshop.activity.LodingActivity"
            )
        )
        assertTrue("Expected TapTarget on LodingActivity countdown skip, got $vipshopCountdown", vipshopCountdown is OcrMatchDecision.TapTarget)
        assertTrue((vipshopCountdown as OcrMatchDecision.TapTarget).evidenceTags.contains("dedicated_splash_countdown"))

        // 2. Dedicated splash activity + plain "跳过" strong pill + bottom promo CTA ("立即逛逛") -> TapTarget
        val plainSkip = OcrTextBlock(id = 3, text = "跳过", bounds = OcrRect(880, 106, 1005, 158))
        val promoCta = OcrTextBlock(id = 4, text = "立即逛逛", bounds = OcrRect(360, 1860, 720, 1940))
        val vipshopPlainPromo = engine.evaluate(
            context(
                blocks = listOf(plainSkip, promoCta),
                shapes = mapOf(3 to strongShape(ButtonShapeKind.PILL, container)),
                packageName = "com.achievo.vipshop",
                activityName = "com.achievo.vipshop.activity.LodingActivity"
            )
        )
        assertTrue("Expected TapTarget on LodingActivity plain skip with promo CTA, got $vipshopPlainPromo", vipshopPlainPromo is OcrMatchDecision.TapTarget)

        // 3. Same strong top-right countdown pill on MainActivity WITHOUT nav/onboarding now matches via splash_corner_countdown
        val onMain = engine.evaluate(
            context(
                blocks = listOf(skipCountdown),
                shapes = mapOf(1 to strongShape(ButtonShapeKind.PILL, container)),
                activityName = "com.achievo.vipshop.activity.MainActivity"
            )
        )
        assertTrue("Expected TapTarget via splash_corner_countdown on clean MainActivity splash, got $onMain", onMain is OcrMatchDecision.TapTarget)
        assertTrue((onMain as OcrMatchDecision.TapTarget).evidenceTags.contains("splash_corner_countdown"))

        // 3b. Control group: on MainActivity with bottom nav tabs or onboarding/privacy cues, the same strong pill must return NoAction
        val onMainWithNavTabs = engine.evaluate(
            context(
                blocks = listOf(
                    skipCountdown,
                    OcrTextBlock(id = 6, text = "首页", bounds = OcrRect(60, 2240, 180, 2320)),
                    OcrTextBlock(id = 7, text = "我的", bounds = OcrRect(880, 2240, 1000, 2320))
                ),
                shapes = mapOf(1 to strongShape(ButtonShapeKind.PILL, container)),
                activityName = "com.achievo.vipshop.activity.MainActivity"
            )
        )
        assertTrue("Bottom nav tabs on MainActivity must veto countdown pill, got $onMainWithNavTabs", onMainWithNavTabs is OcrMatchDecision.NoAction)

        for (guardText in listOf("欢迎使用", "隐私政策")) {
            val onMainWithOnboarding = engine.evaluate(
                context(
                    blocks = listOf(
                        skipCountdown,
                        OcrTextBlock(id = 8, text = guardText, bounds = OcrRect(340, 1820, 740, 1900))
                    ),
                    shapes = mapOf(1 to strongShape(ButtonShapeKind.PILL, container)),
                    activityName = "com.achievo.vipshop.activity.MainActivity"
                )
            )
            assertTrue("Onboarding cue '$guardText' on MainActivity must veto countdown pill, got $onMainWithOnboarding", onMainWithOnboarding is OcrMatchDecision.NoAction)
        }

        // 4. Plain "跳过" WITHOUT promo CTA on WelcomeActivity / LodingActivity (onboarding) must still reject
        val onboarding = engine.evaluate(
            context(
                blocks = listOf(plainSkip, OcrTextBlock(id = 5, text = "欢迎使用", bounds = OcrRect(360, 800, 720, 880))),
                shapes = mapOf(3 to strongShape(ButtonShapeKind.PILL, container)),
                activityName = "com.example.app.LodingActivity"
            )
        )
        assertTrue("Plain skip without promo CTA or ad disclosure must reject, got $onboarding", onboarding is OcrMatchDecision.NoAction)

        // 5. Normal app home screen with tabs and no skip candidate signals normal_app_ui_detected for early OCR stop
        val normalHome = engine.evaluate(
            context(
                blocks = listOf(
                    OcrTextBlock(id = 10, text = "首页", bounds = OcrRect(60, 2240, 180, 2320)),
                    OcrTextBlock(id = 11, text = "通讯录", bounds = OcrRect(340, 2240, 480, 2320)),
                    OcrTextBlock(id = 12, text = "发现", bounds = OcrRect(620, 2240, 740, 2320)),
                    OcrTextBlock(id = 13, text = "我的", bounds = OcrRect(880, 2240, 1000, 2320))
                ),
                packageName = "com.example.social",
                activityName = "com.example.social.ui.MainActivity"
            )
        )
        assertTrue(normalHome is OcrMatchDecision.NoAction)
        assertEquals("normal_app_ui_detected", (normalHome as OcrMatchDecision.NoAction).reason)

        // 6. Protected package (non-mini-program WeChat) is hard-vetoed as protected_package
        val protectedHost = engine.evaluate(
            context(
                blocks = listOf(
                    OcrTextBlock(id = 10, text = "跳过广告", bounds = OcrRect(850, 100, 1020, 170))
                ),
                packageName = "com.tencent.mm",
                activityName = "com.tencent.mm.ui.LauncherUI"
            )
        )
        assertTrue(protectedHost is OcrMatchDecision.NoAction)
        assertEquals("protected_package", (protectedHost as OcrMatchDecision.NoAction).reason)
    }

    @Test
    fun circularOutlineArcPunctuationOnSkipWordIsHandledWithoutRelaxingBareDigitsOrExcludedPhrases() {
        // Real ML Kit output on Yiyangxing red splash ad: thin circle outline parsed as "(跳过",
        // tiny bottom-left "广告" missed, while "向上滑一滑," and "跳转详情页或第三方应用" are read.
        val arcSkip = OcrTextBlock(id = 1, text = "(跳过", bounds = OcrRect(432, 117, 482, 140))
        val swipeUp = OcrTextBlock(id = 2, text = "向上滑一滑,", bounds = OcrRect(417, 1171, 479, 1632))
        val jumpDest = OcrTextBlock(id = 3, text = "跳转详情页或第三方应用", bounds = OcrRect(275, 1882, 621, 1920))
        val weakShape = ButtonShapeEvidence(
            shapeKind = ButtonShapeKind.NONE,
            hasDistinctContainer = false,
            contrastRatio = 1.39f,
            interiorUniformity = 0.86f,
            edgeContinuity = 0.50f,
            hasProgressRing = false,
            containerBounds = null
        )

        val matched = engine.evaluate(
            OcrScreenContext(
                packageName = "com.zhcx.realtimebus",
                activityName = null,
                screenWidth = 887,
                screenHeight = 1920,
                textBlocks = listOf(arcSkip, swipeUp, jumpDest),
                shapeByBlockId = mapOf(1 to weakShape)
            )
        )
        assertTrue("Expected TapTarget for '(跳过' with dual motion + jump disclosure, got $matched", matched is OcrMatchDecision.TapTarget)
        val tap = matched as OcrMatchDecision.TapTarget
        assertTrue(tap.evidenceTags.contains("top_center_splash_skip"))
        assertTrue(tap.evidenceTags.contains("blended_plain_skip"))
        assertEquals(457, tap.tapX)
        assertEquals(128, tap.tapY)

        // "(跳过引导)" must still be rejected by excluded phrases
        val excludedArc = OcrTextBlock(id = 4, text = "(跳过引导)", bounds = OcrRect(420, 117, 560, 145))
        val rejectedExcluded = engine.evaluate(
            OcrScreenContext(
                packageName = "com.zhcx.realtimebus",
                activityName = null,
                screenWidth = 887,
                screenHeight = 1920,
                textBlocks = listOf(excludedArc, swipeUp, jumpDest),
                shapeByBlockId = mapOf(4 to strongShape(ButtonShapeKind.PILL, OcrRect(410, 108, 570, 154)))
            )
        )
        assertTrue("'(跳过引导)' must stay rejected, got $rejectedExcluded", rejectedExcluded is OcrMatchDecision.NoAction)

        // Parenthesized bare digit "(3)" must NEVER become a bare countdown candidate
        val parenthesizedDigit = OcrTextBlock(id = 5, text = "(3)", bounds = OcrRect(890, 110, 960, 165))
        val adBadge = OcrTextBlock(id = 6, text = "广告", bounds = OcrRect(48, 2240, 128, 2290))
        val rejectedDigit = engine.evaluate(
            context(
                blocks = listOf(parenthesizedDigit, adBadge),
                shapes = mapOf(5 to strongShape(ButtonShapeKind.CIRCLE, OcrRect(865, 85, 985, 205)))
            )
        )
        assertTrue("Parenthesized '(3)' must stay rejected, got $rejectedDigit", rejectedDigit is OcrMatchDecision.NoAction)
    }

    @Test
    fun realShot1BaiduPanteneTwoDigitCountdownMergedAndSplitWithTranslucentContourMatches() {
        val brandBadge = OcrTextBlock(id = 1, text = "品牌广告", bounds = OcrRect(48, 108, 205, 160))
        val swipeCta = OcrTextBlock(id = 2, text = "上滑/点击查看详情", bounds = OcrRect(250, 1820, 830, 1895))

        // 整块 "跳过 02" + 半透明弱轮廓
        val wholeSkip = OcrTextBlock(id = 3, text = "跳过 02", bounds = OcrRect(855, 106, 1015, 160))
        val wholeDecision = engine.evaluate(
            context(
                blocks = listOf(brandBadge, swipeCta, wholeSkip),
                shapes = mapOf(3 to weakShape()),
                packageName = "com.baidu.searchbox",
                activityName = "com.baidu.searchbox.MainActivity"
            )
        )
        assertTrue("Expected TapTarget for single-block '跳过 02', got $wholeDecision", wholeDecision is OcrMatchDecision.TapTarget)

        // 拆分为 "跳过" + "02" 两块 + 半透明弱轮廓
        val skipWord = OcrTextBlock(id = 4, text = "跳过", bounds = OcrRect(855, 106, 945, 160))
        val twoDigit = OcrTextBlock(id = 5, text = "02", bounds = OcrRect(955, 106, 1015, 160))
        val splitDecision = engine.evaluate(
            context(
                blocks = listOf(brandBadge, swipeCta, skipWord, twoDigit),
                shapes = mapOf(4 to weakShape()),
                packageName = "com.baidu.searchbox",
                activityName = "com.baidu.searchbox.MainActivity"
            )
        )
        assertTrue("Expected TapTarget for split '跳过' + '02', got $splitDecision", splitDecision is OcrMatchDecision.TapTarget)
    }

    @Test
    fun realShot2TencentVideoShuUemuraDarkTranslucentPlainSkipMatches() {
        val interactiveBadge = OcrTextBlock(id = 1, text = "互动广告", bounds = OcrRect(54, 108, 210, 160))
        val plainSkip = OcrTextBlock(id = 2, text = "跳过", bounds = OcrRect(890, 108, 1010, 160))
        val flipMotion = OcrTextBlock(id = 3, text = "翻转手机", bounds = OcrRect(380, 1760, 700, 1825))
        val jumpStore = OcrTextBlock(id = 4, text = "跳转至植村秀官方旗舰店", bounds = OcrRect(220, 1840, 860, 1905))

        // 黑底深灰半透明纯“跳过”（无强轮廓，依靠双证据命中）
        val multiEvidenceDecision = engine.evaluate(
            context(
                blocks = listOf(interactiveBadge, plainSkip, flipMotion, jumpStore),
                shapes = mapOf(2 to weakShape()),
                packageName = "com.tencent.qqlive",
                activityName = "com.tencent.qqlive.MainActivity"
            )
        )
        assertTrue("Expected TapTarget on dark translucent plain skip with dual evidence, got $multiEvidenceDecision", multiEvidenceDecision is OcrMatchDecision.TapTarget)
        assertTrue((multiEvidenceDecision as OcrMatchDecision.TapTarget).evidenceTags.contains("blended_plain_skip"))

        // 仅保留“互动广告” + 低对比度半透明轮廓（无强轮廓）同样可命中
        val lowContrastDarkPill = ButtonShapeEvidence(
            shapeKind = ButtonShapeKind.NONE,
            hasDistinctContainer = false,
            contrastRatio = 1.20f,
            interiorUniformity = 0.45f,
            edgeContinuity = 0.35f
        )
        val badgeLowContrastDecision = engine.evaluate(
            context(
                blocks = listOf(interactiveBadge, plainSkip),
                shapes = mapOf(2 to lowContrastDarkPill),
                packageName = "com.tencent.qqlive",
                activityName = "com.tencent.qqlive.MainActivity"
            )
        )
        assertTrue("Expected TapTarget on interactive badge + low-contrast plain skip, got $badgeLowContrastDecision", badgeLowContrastDecision is OcrMatchDecision.TapTarget)
    }

    @Test
    fun realShot3BaiduNetdiskMemoryReportTranslucentCountdownMatchesAndCornerCropRetryGateWorks() {
        val title = OcrTextBlock(id = 1, text = "回忆报告", bounds = OcrRect(340, 520, 740, 620))
        val clipboardToast = OcrTextBlock(id = 2, text = "百度网盘正在访问剪贴板", bounds = OcrRect(190, 2140, 890, 2220))
        val lightBlueSkip = OcrTextBlock(id = 3, text = "跳过 3", bounds = OcrRect(860, 108, 1010, 160))

        // 无“广告”字样、无底部 CTA、右上角浅蓝半透明“跳过 3”（无强轮廓）-> OCR 命中
        val decision = engine.evaluate(
            context(
                blocks = listOf(title, clipboardToast, lightBlueSkip),
                shapes = mapOf(3 to weakShape()),
                packageName = "com.baidu.netdisk",
                activityName = "com.baidu.netdisk.MainActivity"
            )
        )
        assertTrue("Expected TapTarget for translucent '跳过 3' without ad badge/CTA, got $decision", decision is OcrMatchDecision.TapTarget)
        assertTrue((decision as OcrMatchDecision.TapTarget).evidenceTags.contains("splash_corner_countdown"))

        // 全图漏认右上角“跳过 3”时，允许触发右上角 2x 裁切重试
        assertTrue(
            engine.shouldRetryTopRightCornerCrop(
                textBlocks = listOf(title, clipboardToast),
                screenWidth = screenW,
                screenHeight = screenH
            )
        )

        // 若页面存在底部导航栏（首页/我的）或隐私政策，严禁触发裁切重试
        assertFalse(
            engine.shouldRetryTopRightCornerCrop(
                textBlocks = listOf(
                    title,
                    OcrTextBlock(id = 4, text = "首页", bounds = OcrRect(60, 2240, 180, 2320)),
                    OcrTextBlock(id = 5, text = "我的", bounds = OcrRect(880, 2240, 1000, 2320))
                ),
                screenWidth = screenW,
                screenHeight = screenH
            )
        )
        assertFalse(
            engine.shouldRetryTopRightCornerCrop(
                textBlocks = listOf(
                    title,
                    OcrTextBlock(id = 6, text = "隐私政策", bounds = OcrRect(340, 1820, 740, 1895))
                ),
                screenWidth = screenW,
                screenHeight = screenH
            )
        )
    }

    @Test
    fun realShot4YuanbaoSplashComplexBackgroundCountdownMatchesWhileNegativePhrasesReject() {
        val yuanbaoBadge = OcrTextBlock(id = 1, text = "广告 元保", bounds = OcrRect(48, 2220, 220, 2275))
        val swipePrompt = OcrTextBlock(id = 2, text = "滑动屏幕", bounds = OcrRect(380, 1740, 700, 1805))
        val jumpDesc = OcrTextBlock(id = 3, text = "跳转至详情页或第三方应用", bounds = OcrRect(200, 1825, 880, 1890))

        // 雪松复杂背景上的半透明“跳过 3”与“跳过/3”（无强轮廓）均命中 TapTarget
        for (skipText in listOf("跳过 3", "跳过/3")) {
            val skipBlock = OcrTextBlock(id = 4, text = skipText, bounds = OcrRect(860, 108, 1010, 160))
            val decision = engine.evaluate(
                context(
                    blocks = listOf(yuanbaoBadge, swipePrompt, jumpDesc, skipBlock),
                    shapes = mapOf(4 to weakShape()),
                    packageName = "com.yuanbao.insurance",
                    activityName = "com.yuanbao.insurance.MainActivity"
                )
            )
            assertTrue("Expected TapTarget for Yuanbao '$skipText', got $decision", decision is OcrMatchDecision.TapTarget)
        }

        // 负面词坚决返回 NoAction（即便有强轮廓与完整广告披露）
        val container = OcrRect(835, 92, 1030, 172)
        for (rejectedText in listOf("Skip 15s", "奖励跳过", "不可跳过")) {
            val badBlock = OcrTextBlock(id = 5, text = rejectedText, bounds = OcrRect(845, 108, 1020, 160))
            val decision = engine.evaluate(
                context(
                    blocks = listOf(yuanbaoBadge, swipePrompt, jumpDesc, badBlock),
                    shapes = mapOf(5 to strongShape(ButtonShapeKind.PILL, container)),
                    packageName = "com.yuanbao.insurance",
                    activityName = "com.yuanbao.insurance.MainActivity"
                )
            )
            assertTrue("Expected NoAction for '$rejectedText', got $decision", decision is OcrMatchDecision.NoAction)
        }
    }

    @Test
    fun dedicatedSplashActivityRecognizesSplashVariantsAndRejectsNormalPages() {
        assertTrue(OcrSkipDecisionEngine.isDedicatedSplashActivity("com.huawei.himovie.SplashScreenActivity"))
        assertTrue(OcrSkipDecisionEngine.isDedicatedSplashActivity("com.tencent.qqlive.SplashHomeActivity"))
        assertTrue(OcrSkipDecisionEngine.isDedicatedSplashActivity("SplashMainActivity"))
        assertFalse(OcrSkipDecisionEngine.isDedicatedSplashActivity("MainActivity"))
        assertFalse(OcrSkipDecisionEngine.isDedicatedSplashActivity("PageActivity"))
    }

    @Test
    fun strollerSplashOcrLayoutTapsTopCenterSkipWithoutStrongShapeAndVetoesTouchingCommercialCta() {
        val topCenterSkip = OcrTextBlock(id = 1, text = "(跳过", bounds = OcrRect(432, 116, 485, 142))
        val separatedCta = OcrTextBlock(id = 2, text = "立即获取", bounds = OcrRect(692, 96, 816, 134))
        val verticalSwipe = OcrTextBlock(id = 3, text = "向上滑 |滑跳转", bounds = OcrRect(399, 1152, 461, 1651))
        val jumpDest = OcrTextBlock(id = 4, text = "跳转详情页或第三方应用", bounds = OcrRect(220, 1840, 667, 1895))

        val decision = engine.evaluate(
            OcrScreenContext(
                packageName = "com.zhcx.realtimebus",
                activityName = "com.zhcx.realtimebus.StartUpPagerActivity",
                screenWidth = 887,
                screenHeight = 1920,
                textBlocks = listOf(topCenterSkip, separatedCta, verticalSwipe, jumpDest),
                shapeByBlockId = mapOf(1 to weakShape(ButtonShapeKind.NONE)) // contrastRatio = 1.15f
            )
        )
        assertTrue("Expected TapTarget on stroller top-center '(跳过', got $decision", decision is OcrMatchDecision.TapTarget)
        val tap = decision as OcrMatchDecision.TapTarget
        assertEquals(1, tap.matchedBlockId)
        assertEquals(topCenterSkip.bounds.centerX, tap.tapX)
        assertEquals(topCenterSkip.bounds.centerY, tap.tapY)
        assertTrue(tap.evidenceTags.contains("top_center_splash_skip"))

        // Touching / overlapping "立即获取" within 4px right next to "跳过" -> dangerous_adjacent_commercial_text
        val skip = OcrTextBlock(id = 10, text = "跳过", bounds = OcrRect(760, 100, 840, 148))
        val touchingCta = OcrTextBlock(id = 11, text = "立即获取", bounds = OcrRect(844, 100, 1000, 148))
        val adBadge = OcrTextBlock(id = 12, text = "广告", bounds = OcrRect(48, 2240, 128, 2290))
        val touchingDecision = engine.evaluate(
            context(
                blocks = listOf(skip, touchingCta, adBadge),
                shapes = mapOf(10 to strongShape(ButtonShapeKind.PILL))
            )
        )
        assertTrue("Expected NoAction for touching 立即获取, got $touchingDecision", touchingDecision is OcrMatchDecision.NoAction)
        assertEquals("dangerous_adjacent_commercial_text", (touchingDecision as OcrMatchDecision.NoAction).reason)
    }

    @Test
    fun overlappingCornerCropCandidateSubsumesBareDigitWhileDisjointCandidatesRemainAmbiguous() {
        val bareDigit = OcrTextBlock(id = 1, text = "2", bounds = OcrRect(790, 106, 810, 134))
        val cornerCropSkip = OcrTextBlock(id = 2, text = "跳过 2", bounds = OcrRect(734, 106, 810, 134))
        val huaweiAdBadge = OcrTextBlock(id = 3, text = "广告 华为", bounds = OcrRect(40, 1820, 180, 1860))

        val subsumedDecision = engine.evaluate(
            OcrScreenContext(
                packageName = "com.huawei.music",
                activityName = "com.huawei.music.PageActivity",
                screenWidth = 887,
                screenHeight = 1920,
                textBlocks = listOf(bareDigit, cornerCropSkip, huaweiAdBadge),
                shapeByBlockId = mapOf(2 to weakShape(ButtonShapeKind.NONE))
            )
        )
        assertTrue("Expected TapTarget after subsuming overlapping bare digit, got $subsumedDecision", subsumedDecision is OcrMatchDecision.TapTarget)
        val tap = subsumedDecision as OcrMatchDecision.TapTarget
        assertEquals(2, tap.matchedBlockId)
        assertEquals(cornerCropSkip.bounds.centerX, tap.tapX)
        assertEquals(cornerCropSkip.bounds.centerY, tap.tapY)

        // Two disjoint candidates ("跳过 2" top-right and "跳过 2" top-left) must still veto as ambiguous
        val topLeftSkip = OcrTextBlock(id = 4, text = "跳过 2", bounds = OcrRect(40, 106, 120, 134))
        val disjointDecision = engine.evaluate(
            OcrScreenContext(
                packageName = "com.huawei.music",
                activityName = "com.huawei.music.PageActivity",
                screenWidth = 887,
                screenHeight = 1920,
                textBlocks = listOf(cornerCropSkip, topLeftSkip, huaweiAdBadge),
                shapeByBlockId = mapOf(
                    2 to strongShape(ButtonShapeKind.PILL),
                    4 to strongShape(ButtonShapeKind.PILL)
                )
            )
        )
        assertTrue("Expected NoAction for two disjoint skip candidates, got $disjointDecision", disjointDecision is OcrMatchDecision.NoAction)
        assertEquals("ambiguous_multiple_candidates", (disjointDecision as OcrMatchDecision.NoAction).reason)
    }

    @Test
    fun faintWhiteBackgroundPlainSkipInIsolatedTopRightCornerWithHuaweiAdBadgeMatches() {
        val faintSkip = OcrTextBlock(id = 1, text = "跳过", bounds = OcrRect(900, 110, 1010, 160))
        val huaweiAdBadge = OcrTextBlock(id = 2, text = "广告 华为", bounds = OcrRect(48, 2220, 210, 2270))
        val faintShape = ButtonShapeEvidence(
            shapeKind = ButtonShapeKind.NONE,
            hasDistinctContainer = false,
            contrastRatio = 1.08f,
            interiorUniformity = 0.85f,
            edgeContinuity = 0.20f
        )
        assertFalse(faintShape.isStrongButtonShape)

        val decision = engine.evaluate(
            context(
                blocks = listOf(faintSkip, huaweiAdBadge),
                shapes = mapOf(1 to faintShape),
                packageName = "com.huawei.music",
                activityName = "com.huawei.music.PageActivity"
            )
        )
        assertTrue("Expected TapTarget for faint isolated top-right plain 跳过 with 广告 华为, got $decision", decision is OcrMatchDecision.TapTarget)
        val tap = decision as OcrMatchDecision.TapTarget
        assertEquals(1, tap.matchedBlockId)
        assertEquals("OCR:跳过", tap.ruleLabel)
        assertTrue(tap.evidenceTags.contains("blended_plain_skip"))
    }
}
