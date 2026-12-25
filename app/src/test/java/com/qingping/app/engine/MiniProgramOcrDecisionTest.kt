package com.qingping.app.engine

import com.qingping.app.engine.ocr.ButtonShapeEvidence
import com.qingping.app.engine.ocr.ButtonShapeKind
import com.qingping.app.engine.ocr.OcrMatchDecision
import com.qingping.app.engine.ocr.OcrRect
import com.qingping.app.engine.ocr.OcrScreenContext
import com.qingping.app.engine.ocr.OcrSkipDecisionEngine
import com.qingping.app.engine.ocr.OcrTextBlock
import com.qingping.app.ocr.MiniProgramOcrCornerHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniProgramOcrDecisionTest {

    private val engine = OcrSkipDecisionEngine()
    private val screenW = 1080
    private val screenH = 2400

    private fun miniProgramContext(
        blocks: List<OcrTextBlock>,
        shapes: Map<Int, ButtonShapeEvidence> = emptyMap(),
        hasProtectedAccessibilityNode: Boolean = false
    ) = OcrScreenContext(
        packageName = "com.tencent.mm",
        activityName = "com.tencent.mm.plugin.appbrand.ui.AppBrandUI",
        screenWidth = screenW,
        screenHeight = screenH,
        textBlocks = blocks,
        shapeByBlockId = shapes,
        hasProtectedAccessibilityNode = hasProtectedAccessibilityNode,
        isMiniProgramHost = true
    )

    @Test
    fun topLeftMiniProgramAdWithAllThreeEvidencesTapsSkipAndIgnoresTopRightCapsule() {
        val decision = engine.evaluate(
            miniProgramContext(
                blocks = listOf(
                    OcrTextBlock(1, "广告", OcrRect(36, 100, 110, 146)),
                    OcrTextBlock(2, "跳过 4s", OcrRect(126, 100, 274, 146)),
                    // Top-right mini-program capsule controls must be hard-excluded
                    OcrTextBlock(3, "更多", OcrRect(760, 100, 840, 146)),
                    OcrTextBlock(4, "关闭小程序", OcrRect(850, 100, 1040, 146))
                )
            )
        )

        assertTrue("Expected TapTarget, got $decision", decision is OcrMatchDecision.TapTarget)
        val tap = decision as OcrMatchDecision.TapTarget
        assertEquals(2, tap.matchedBlockId)
        assertEquals(200, tap.tapX)
        assertEquals(123, tap.tapY)
        assertEquals("OCR:小程序广告跳过", tap.ruleLabel)
        assertTrue(tap.evidenceTags.contains("miniprogram_host"))
        assertTrue(tap.evidenceTags.contains("independent_ad_badge"))
        assertTrue(tap.evidenceTags.contains("countdown_ge_2s"))
    }

    @Test
    fun topLeftCloseWordAllowedWhenPairedWithIndependentAdBadgeAndCountdownGe2s() {
        val splitDecision = engine.evaluate(
            miniProgramContext(
                blocks = listOf(
                    OcrTextBlock(1, "广告 | 3s", OcrRect(36, 104, 180, 148)),
                    OcrTextBlock(2, "关闭", OcrRect(194, 104, 278, 148))
                )
            )
        )
        assertTrue("Expected TapTarget, got $splitDecision", splitDecision is OcrMatchDecision.TapTarget)
        val tap = splitDecision as OcrMatchDecision.TapTarget
        assertEquals(2, tap.matchedBlockId)
        assertEquals(236, tap.tapX)
        assertEquals(126, tap.tapY)

        val boundaryTwoSeconds = engine.evaluate(
            miniProgramContext(
                blocks = listOf(
                    OcrTextBlock(1, "广告", OcrRect(36, 104, 110, 148)),
                    OcrTextBlock(2, "2s", OcrRect(120, 104, 170, 148)),
                    OcrTextBlock(3, "关闭", OcrRect(182, 104, 266, 148))
                )
            )
        )
        assertTrue("Expected TapTarget for 2s boundary, got $boundaryTwoSeconds", boundaryTwoSeconds is OcrMatchDecision.TapTarget)
    }

    @Test
    fun topLeftSkipEnglishAndExplicitAdSkipWithIndependentBadgeSucceed() {
        val skipEn = engine.evaluate(
            miniProgramContext(
                blocks = listOf(
                    OcrTextBlock(1, "广告", OcrRect(36, 100, 110, 146)),
                    OcrTextBlock(2, "Skip 5s", OcrRect(126, 100, 286, 146))
                )
            )
        )
        assertTrue("Expected TapTarget for Skip 5s, got $skipEn", skipEn is OcrMatchDecision.TapTarget)

        val explicitSkip = engine.evaluate(
            miniProgramContext(
                blocks = listOf(
                    OcrTextBlock(1, "广告", OcrRect(36, 100, 110, 146)),
                    OcrTextBlock(2, "跳过广告 3s", OcrRect(126, 100, 340, 146))
                )
            )
        )
        assertTrue("Expected TapTarget for explicit ad skip + badge, got $explicitSkip", explicitSkip is OcrMatchDecision.TapTarget)
    }

    @Test
    fun rejectsZeroAndOneSecondCountdownsAndOutOfRangeCountdowns() {
        val oneSec = engine.evaluate(
            miniProgramContext(
                blocks = listOf(
                    OcrTextBlock(1, "广告", OcrRect(36, 100, 110, 146)),
                    OcrTextBlock(2, "跳过 1s", OcrRect(126, 100, 274, 146))
                )
            )
        )
        assertTrue("1s must be rejected, got $oneSec", oneSec is OcrMatchDecision.NoAction)

        val zeroSec = engine.evaluate(
            miniProgramContext(
                blocks = listOf(
                    OcrTextBlock(1, "广告", OcrRect(36, 100, 110, 146)),
                    OcrTextBlock(2, "跳过 0秒", OcrRect(126, 100, 274, 146))
                )
            )
        )
        assertTrue("0s must be rejected, got $zeroSec", zeroSec is OcrMatchDecision.NoAction)

        val adjacentOneSec = engine.evaluate(
            miniProgramContext(
                blocks = listOf(
                    OcrTextBlock(1, "广告 | 1s", OcrRect(36, 100, 180, 146)),
                    OcrTextBlock(2, "关闭", OcrRect(194, 100, 278, 146))
                )
            )
        )
        assertTrue("Adjacent 1s must be rejected, got $adjacentOneSec", adjacentOneSec is OcrMatchDecision.NoAction)

        val longRewardCountdown = engine.evaluate(
            miniProgramContext(
                blocks = listOf(
                    OcrTextBlock(1, "广告", OcrRect(36, 100, 110, 146)),
                    OcrTextBlock(2, "跳过 15s", OcrRect(126, 100, 286, 146))
                )
            )
        )
        assertTrue("15s reward countdown must be rejected, got $longRewardCountdown", longRewardCountdown is OcrMatchDecision.NoAction)
    }

    @Test
    fun rejectsMissingIndependentAdBadgeAntiAdTextOrBottomBadge() {
        // "跳过广告 3s" alone lacks an independent "广告" badge
        val noIndependentBadge = engine.evaluate(
            miniProgramContext(
                blocks = listOf(
                    OcrTextBlock(1, "跳过广告 3s", OcrRect(40, 100, 280, 148))
                )
            )
        )
        assertTrue("Expected NoAction without independent badge, got $noIndependentBadge", noIndependentBadge is OcrMatchDecision.NoAction)

        // Anti-ad text is not an ad badge
        val antiAd = engine.evaluate(
            miniProgramContext(
                blocks = listOf(
                    OcrTextBlock(1, "去广告", OcrRect(36, 100, 130, 146)),
                    OcrTextBlock(2, "跳过 3s", OcrRect(142, 100, 286, 146))
                )
            )
        )
        assertTrue("Expected NoAction for anti-ad text, got $antiAd", antiAd is OcrMatchDecision.NoAction)

        // Bottom-of-screen ad badge is NOT in the top-left header cluster
        val bottomBadge = engine.evaluate(
            miniProgramContext(
                blocks = listOf(
                    OcrTextBlock(1, "跳过 3s", OcrRect(40, 100, 200, 146)),
                    OcrTextBlock(2, "广告", OcrRect(40, 2240, 120, 2290))
                )
            )
        )
        assertTrue("Expected NoAction when ad badge is at bottom, got $bottomBadge", bottomBadge is OcrMatchDecision.NoAction)
    }

    @Test
    fun hardExcludesTopRightCapsuleZoneAndHostCapsuleWords() {
        // Everything in top-right capsule zone must be rejected
        val topRightOnly = engine.evaluate(
            miniProgramContext(
                blocks = listOf(
                    OcrTextBlock(1, "广告", OcrRect(760, 100, 830, 146)),
                    OcrTextBlock(2, "跳过 4s", OcrRect(840, 100, 1020, 146))
                )
            )
        )
        assertTrue("Top-right capsule zone must be rejected, got $topRightOnly", topRightOnly is OcrMatchDecision.NoAction)

        // Host capsule words even in top-left must be rejected
        val capsuleWordInTopLeft = engine.evaluate(
            miniProgramContext(
                blocks = listOf(
                    OcrTextBlock(1, "广告", OcrRect(36, 100, 110, 146)),
                    OcrTextBlock(2, "关闭", OcrRect(120, 100, 194, 146)),
                    OcrTextBlock(3, "小程序", OcrRect(198, 100, 310, 146)),
                    OcrTextBlock(4, "3s", OcrRect(320, 100, 370, 146))
                )
            )
        )
        assertTrue("Split 关闭小程序 must be rejected, got $capsuleWordInTopLeft", capsuleWordInTopLeft is OcrMatchDecision.NoAction)

        // Bare countdown without explicit skip/close wording must be rejected
        val bareCountdown = engine.evaluate(
            miniProgramContext(
                blocks = listOf(
                    OcrTextBlock(1, "广告", OcrRect(36, 100, 110, 146)),
                    OcrTextBlock(2, "4s", OcrRect(126, 100, 190, 146))
                )
            )
        )
        assertTrue("Bare countdown must be rejected in mini-programs, got $bareCountdown", bareCountdown is OcrMatchDecision.NoAction)

        // Plain 关闭 without countdown must be rejected
        val plainClose = engine.evaluate(
            miniProgramContext(
                blocks = listOf(
                    OcrTextBlock(1, "广告", OcrRect(36, 100, 110, 146)),
                    OcrTextBlock(2, "关闭", OcrRect(126, 100, 210, 146))
                )
            )
        )
        assertTrue("Plain 关闭 without countdown must be rejected, got $plainClose", plainClose is OcrMatchDecision.NoAction)
    }

    @Test
    fun preservesProtectedUiHardVetoesInMiniPrograms() {
        val paymentVeto = engine.evaluate(
            miniProgramContext(
                blocks = listOf(
                    OcrTextBlock(1, "广告", OcrRect(36, 100, 110, 146)),
                    OcrTextBlock(2, "跳过 4s", OcrRect(126, 100, 274, 146)),
                    OcrTextBlock(3, "确认支付", OcrRect(360, 1800, 720, 1900))
                )
            )
        )
        assertTrue("Protected payment UI must veto mini-program tap, got $paymentVeto", paymentVeto is OcrMatchDecision.NoAction)
        assertEquals("protected_ui_detected", (paymentVeto as OcrMatchDecision.NoAction).reason)

        val a11yProtectedVeto = engine.evaluate(
            miniProgramContext(
                blocks = listOf(
                    OcrTextBlock(1, "广告", OcrRect(36, 100, 110, 146)),
                    OcrTextBlock(2, "跳过 4s", OcrRect(126, 100, 274, 146))
                ),
                hasProtectedAccessibilityNode = true
            )
        )
        assertEquals(OcrMatchDecision.NoAction("protected_accessibility_node"), a11yProtectedVeto)
    }

    @Test
    fun nonMiniProgramBehaviorRemainsUnchanged() {
        val textBounds = OcrRect(860, 100, 1000, 148)
        val containerBounds = OcrRect(830, 86, 1030, 162)
        val decision = engine.evaluate(
            OcrScreenContext(
                packageName = "com.example.normal",
                activityName = "com.example.normal.SplashActivity",
                screenWidth = screenW,
                screenHeight = screenH,
                textBlocks = listOf(
                    OcrTextBlock(1, "跳过 3s", textBounds),
                    OcrTextBlock(2, "广告", OcrRect(48, 2240, 130, 2290))
                ),
                shapeByBlockId = mapOf(
                    1 to ButtonShapeEvidence(
                        shapeKind = ButtonShapeKind.PILL,
                        hasDistinctContainer = true,
                        contrastRatio = 2.4f,
                        interiorUniformity = 0.78f,
                        edgeContinuity = 0.82f,
                        containerBounds = containerBounds
                    )
                ),
                isMiniProgramHost = false
            )
        )
        assertTrue("Normal splash flow must still succeed, got $decision", decision is OcrMatchDecision.TapTarget)
        assertEquals("OCR:倒计时跳过", (decision as OcrMatchDecision.TapTarget).ruleLabel)
    }

    @Test
    fun miniProgramCornerHelperMapsTopLeftCoordinatesAndDeduplicatesOverlaps() {
        val cropBounds = MiniProgramOcrCornerHelper.computeTopLeftCropBounds(screenW, screenH)
        assertNotNull(cropBounds)
        assertEquals(OcrRect(0, 48, 518, 576), cropBounds)

        // 2x upscaled block inside crop: (72, 104, 220, 196) -> full-screen (36, 100, 110, 146)
        val mapped = MiniProgramOcrCornerHelper.mapCornerBlocksToFullScreen(
            cornerBlocks = listOf(
                OcrTextBlock(1, "广告", OcrRect(72, 104, 220, 196)),
                OcrTextBlock(2, "跳过 3s", OcrRect(252, 104, 548, 196))
            ),
            cropBounds = cropBounds!!,
            fullWidth = screenW,
            fullHeight = screenH
        )
        assertEquals(2, mapped.size)
        assertEquals(OcrRect(36, 100, 110, 146), mapped[0].bounds)
        assertEquals(OcrRect(126, 100, 274, 146), mapped[1].bounds)

        // Merge with full-frame blocks:
        // - Identical overlapping "广告" is deduplicated to 1 copy
        // - Full-frame straddling protected-UI block crossing crop right edge is preserved untouched
        val fullBlocks = listOf(
            OcrTextBlock(1, "广告", OcrRect(38, 102, 108, 144)),
            OcrTextBlock(2, "确认支付密码", OcrRect(360, 400, 720, 460))
        )
        val merged = MiniProgramOcrCornerHelper.mergeFullAndCornerBlocks(
            fullBlocks = fullBlocks,
            mappedCornerBlocks = mapped + OcrTextBlock(3, "确认支", OcrRect(360, 400, 516, 460)),
            cropBounds = cropBounds
        )
        assertEquals(3, merged.size)
        assertEquals(1, merged.count { it.text == "广告" })
        assertEquals(1, merged.count { it.text == "跳过 3s" })
        assertEquals(1, merged.count { it.text == "确认支付密码" })
    }
}
