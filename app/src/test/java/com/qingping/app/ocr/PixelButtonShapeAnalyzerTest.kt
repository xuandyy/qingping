package com.qingping.app.ocr

import com.qingping.app.engine.ocr.ButtonShapeKind
import com.qingping.app.engine.ocr.OcrRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.min

class PixelButtonShapeAnalyzerTest {

    @Test
    fun detectsDarkPillBadgeOverLightBackground() {
        val width = 220
        val height = 110
        val pixels = IntArray(width * height)
        fillRect(pixels, width, height, 0xFFF2F2F2.toInt())

        val pillRect = OcrRect(left = 40, top = 31, right = 180, bottom = 79)
        drawRoundedRect(
            pixels = pixels,
            width = width,
            height = height,
            rect = pillRect,
            radius = 24f,
            color = 0xFF424242.toInt()
        )

        val textRect = OcrRect(left = 60, top = 42, right = 160, bottom = 68)
        drawSyntheticGlyphStrokes(pixels, width, textRect, 0xFFFFFFFF.toInt())

        val roiOffsetX = 820
        val roiOffsetY = 90
        val evidence = PixelButtonShapeAnalyzer.analyzeRoiPixels(
            pixels = pixels,
            roiWidth = width,
            roiHeight = height,
            textRectInRoi = textRect,
            roiOffsetX = roiOffsetX,
            roiOffsetY = roiOffsetY
        )

        assertTrue("Expected strong button shape for dark pill", evidence.isStrongButtonShape)
        assertTrue(evidence.hasDistinctContainer)
        assertTrue(
            "Expected PILL or ROUNDED_RECT, got ${evidence.shapeKind}",
            evidence.shapeKind == ButtonShapeKind.PILL || evidence.shapeKind == ButtonShapeKind.ROUNDED_RECT
        )
        assertEquals(ButtonShapeKind.PILL, evidence.shapeKind)
        assertTrue("Expected high contrast ratio", evidence.contrastRatio >= 4f)
        assertTrue("Expected high interior uniformity", evidence.interiorUniformity >= 0.85f)
        assertTrue("Expected high edge continuity", evidence.edgeContinuity >= 0.85f)

        val bounds = evidence.containerBounds
        assertNotNull(bounds)
        bounds!!
        assertTrue(abs(bounds.left - (roiOffsetX + pillRect.left)) <= 3)
        assertTrue(abs(bounds.top - (roiOffsetY + pillRect.top)) <= 3)
        assertTrue(abs(bounds.right - (roiOffsetX + pillRect.right)) <= 3)
        assertTrue(abs(bounds.bottom - (roiOffsetY + pillRect.bottom)) <= 3)
    }

    @Test
    fun detectsCircularCountdownBadgeOverBrightBackground() {
        val width = 140
        val height = 140
        val pixels = IntArray(width * height)
        fillRect(pixels, width, height, 0xFFFFFFFF.toInt())

        val circleRect = OcrRect(left = 40, top = 40, right = 100, bottom = 100)
        drawRoundedRect(
            pixels = pixels,
            width = width,
            height = height,
            rect = circleRect,
            radius = 30f,
            color = 0xFF363636.toInt()
        )

        val textRect = OcrRect(left = 56, top = 58, right = 84, bottom = 82)
        drawSyntheticGlyphStrokes(pixels, width, textRect, 0xFFFFFFFF.toInt())

        val evidence = PixelButtonShapeAnalyzer.analyzeRoiPixels(
            pixels = pixels,
            roiWidth = width,
            roiHeight = height,
            textRectInRoi = textRect,
            roiOffsetX = 900,
            roiOffsetY = 80
        )

        assertTrue("Expected strong button shape for circular badge", evidence.isStrongButtonShape)
        assertTrue(evidence.hasDistinctContainer)
        assertEquals(ButtonShapeKind.CIRCLE, evidence.shapeKind)
        assertTrue(evidence.interiorUniformity >= 0.85f)
        assertTrue(evidence.edgeContinuity >= 0.85f)

        val bounds = evidence.containerBounds
        assertNotNull(bounds)
        bounds!!
        assertTrue(abs(bounds.left - 940) <= 3)
        assertTrue(abs(bounds.top - 120) <= 3)
        assertTrue(abs(bounds.right - 1000) <= 3)
        assertTrue(abs(bounds.bottom - 180) <= 3)
    }

    @Test
    fun rejectsPlainWhiteTextDirectlyOverFlatUniformBackground() {
        val width = 200
        val height = 100
        val pixels = IntArray(width * height)
        fillRect(pixels, width, height, 0xFF2E2E2E.toInt())

        val textRect = OcrRect(left = 55, top = 36, right = 145, bottom = 64)
        drawSyntheticGlyphStrokes(pixels, width, textRect, 0xFFFFFFFF.toInt())

        val evidence = PixelButtonShapeAnalyzer.analyzeRoiPixels(
            pixels = pixels,
            roiWidth = width,
            roiHeight = height,
            textRectInRoi = textRect,
            roiOffsetX = 0,
            roiOffsetY = 0
        )

        assertFalse("Bare text on flat background must not be treated as button", evidence.isStrongButtonShape)
        assertFalse(evidence.hasDistinctContainer)
        assertEquals(ButtonShapeKind.NONE, evidence.shapeKind)
        assertNull(evidence.containerBounds)
    }

    @Test
    fun rejectsPlainTextOverNoisyTexturedPhotoBackground() {
        val width = 200
        val height = 100
        val pixels = IntArray(width * height)
        fillNoisyPhotoTexture(pixels, width, height)

        val textRect = OcrRect(left = 55, top = 36, right = 145, bottom = 64)
        drawSyntheticGlyphStrokes(pixels, width, textRect, 0xFFFFFFFF.toInt())

        val evidence = PixelButtonShapeAnalyzer.analyzeRoiPixels(
            pixels = pixels,
            roiWidth = width,
            roiHeight = height,
            textRectInRoi = textRect,
            roiOffsetX = 0,
            roiOffsetY = 0
        )

        assertFalse("Bare text over noisy photo must not be treated as button", evidence.isStrongButtonShape)
        assertFalse(evidence.hasDistinctContainer)
        assertEquals(ButtonShapeKind.NONE, evidence.shapeKind)
        assertNull(evidence.containerBounds)
    }

    @Test
    fun detectsEqualLuminanceColoredPillViaChromaFallback() {
        val width = 220
        val height = 110
        val pixels = IntArray(width * height)
        // Neutral gray with luminance ~0.205
        fillRect(pixels, width, height, 0xFF7D7D7D.toInt())

        // Blue pill with nearly equal luminance (~0.199) but distinct chromaticity
        val pillRect = OcrRect(left = 42, top = 31, right = 178, bottom = 79)
        drawRoundedRect(
            pixels = pixels,
            width = width,
            height = height,
            rect = pillRect,
            radius = 24f,
            color = 0xFF3A7BD5.toInt()
        )

        val textRect = OcrRect(left = 62, top = 42, right = 158, bottom = 68)
        drawSyntheticGlyphStrokes(pixels, width, textRect, 0xFFFFFFFF.toInt())

        val evidence = PixelButtonShapeAnalyzer.analyzeRoiPixels(
            pixels = pixels,
            roiWidth = width,
            roiHeight = height,
            textRectInRoi = textRect,
            roiOffsetX = 0,
            roiOffsetY = 0
        )

        assertTrue("Equal-luminance colored pill should trigger chroma fallback", evidence.isStrongButtonShape)
        assertEquals(ButtonShapeKind.PILL, evidence.shapeKind)
        assertTrue(evidence.contrastRatio >= 1.8f)
    }

    @Test
    fun rejectsFullWidthHeaderBandRunningFlushToRoiEdges() {
        val width = 200
        val height = 100
        val pixels = IntArray(width * height)
        fillRect(pixels, width, height, 0xFFF5F5F5.toInt())

        for (y in 26 until 74) {
            val rowOffset = y * width
            for (x in 0 until width) {
                pixels[rowOffset + x] = 0xFF282828.toInt()
            }
        }

        val textRect = OcrRect(left = 55, top = 38, right = 145, bottom = 62)
        drawSyntheticGlyphStrokes(pixels, width, textRect, 0xFFFFFFFF.toInt())

        val evidence = PixelButtonShapeAnalyzer.analyzeRoiPixels(
            pixels = pixels,
            roiWidth = width,
            roiHeight = height,
            textRectInRoi = textRect,
            roiOffsetX = 0,
            roiOffsetY = 0
        )

        assertFalse("Full-width banner must not be classified as compact button", evidence.isStrongButtonShape)
        assertEquals(ButtonShapeKind.NONE, evidence.shapeKind)
    }

    @Test
    fun detectsProgressRingOnGrayCircleWithPartialRedArcButNotOnSmallSolidRedDot() {
        // 1. Gray countdown circle (diameter ~116px) on cream background with a partial red arc (~50% perimeter)
        val width = 200
        val height = 200
        val ringPixels = IntArray(width * height)
        fillRect(ringPixels, width, height, 0xFFF5F0E6.toInt())

        val cx = 100f
        val cy = 100f
        val outerR = 58f
        val innerR = 52f
        for (y in 0 until height) {
            val rowOffset = y * width
            val dy = y - cy
            for (x in 0 until width) {
                val dx = x - cx
                val distSq = dx * dx + dy * dy
                if (distSq <= innerR * innerR) {
                    ringPixels[rowOffset + x] = 0xFF8C8C8C.toInt()
                } else if (distSq <= outerR * outerR) {
                    // Partial red progress arc along top-right and bottom-right half (dx >= 0)
                    if (dx >= 0f) {
                        ringPixels[rowOffset + x] = 0xFFE63232.toInt()
                    } else {
                        ringPixels[rowOffset + x] = 0xFF8C8C8C.toInt()
                    }
                }
            }
        }

        // Single digit "2" (~26x38px) centered inside the gray circle
        val digitRect = OcrRect(left = 87, top = 81, right = 113, bottom = 119)
        drawSyntheticGlyphStrokes(ringPixels, width, digitRect, 0xFFFFFFFF.toInt())

        val ringEvidence = PixelButtonShapeAnalyzer.analyzeRoiPixels(
            pixels = ringPixels,
            roiWidth = width,
            roiHeight = height,
            textRectInRoi = digitRect,
            roiOffsetX = 820,
            roiOffsetY = 50
        )

        assertTrue("Expected strong circle shape for progress-ring badge", ringEvidence.isStrongButtonShape)
        assertEquals(ButtonShapeKind.CIRCLE, ringEvidence.shapeKind)
        assertTrue("Expected hasProgressRing == true for partial red arc", ringEvidence.hasProgressRing)
        val ringBounds = ringEvidence.containerBounds
        assertNotNull(ringBounds)
        ringBounds!!
        assertTrue("Expected full circle width ~110px, got ${ringBounds.width}", ringBounds.width in 98..124)

        // 2. Small solid red notification dot (diameter ~44px) on white background with white "2"
        val dotW = 140
        val dotH = 140
        val dotPixels = IntArray(dotW * dotH)
        fillRect(dotPixels, dotW, dotH, 0xFFFFFFFF.toInt())

        val dotRect = OcrRect(left = 48, top = 48, right = 92, bottom = 92)
        drawRoundedRect(
            pixels = dotPixels,
            width = dotW,
            height = dotH,
            rect = dotRect,
            radius = 22f,
            color = 0xFFE53935.toInt()
        )
        val dotTextRect = OcrRect(left = 61, top = 58, right = 79, bottom = 82)
        drawSyntheticGlyphStrokes(dotPixels, dotW, dotTextRect, 0xFFFFFFFF.toInt())

        val dotEvidence = PixelButtonShapeAnalyzer.analyzeRoiPixels(
            pixels = dotPixels,
            roiWidth = dotW,
            roiHeight = dotH,
            textRectInRoi = dotTextRect,
            roiOffsetX = 900,
            roiOffsetY = 90
        )

        assertTrue("Solid red dot is still a circle shape", dotEvidence.shapeKind == ButtonShapeKind.CIRCLE)
        assertFalse("Solid red dot must NOT report hasProgressRing", dotEvidence.hasProgressRing)
    }

    @Test
    fun detectsOutlinedWhitePillWithThinGrayBorderOverWhiteBackground() {
        // Real-world Ad A (Youdao): white pill with thin gray outline on pure white footer
        val width = 220
        val height = 110
        val pixels = IntArray(width * height)
        fillRect(pixels, width, height, 0xFFFFFFFF.toInt())

        val outerPill = OcrRect(left = 38, top = 30, right = 182, bottom = 80)
        val innerPill = OcrRect(left = 40, top = 32, right = 180, bottom = 78)
        drawRoundedRect(pixels, width, height, outerPill, radius = 25f, color = 0xFFCCCCCC.toInt())
        drawRoundedRect(pixels, width, height, innerPill, radius = 23f, color = 0xFFFFFFFF.toInt())

        val textRect = OcrRect(left = 62, top = 43, right = 158, bottom = 67)
        drawSyntheticGlyphStrokes(pixels, width, textRect, 0xFF333333.toInt())

        val roiOffsetX = 800
        val roiOffsetY = 2080
        val evidence = PixelButtonShapeAnalyzer.analyzeRoiPixels(
            pixels = pixels,
            roiWidth = width,
            roiHeight = height,
            textRectInRoi = textRect,
            roiOffsetX = roiOffsetX,
            roiOffsetY = roiOffsetY
        )

        assertTrue("Expected strong button shape for outlined white pill", evidence.isStrongButtonShape)
        assertTrue(evidence.hasDistinctContainer)
        assertEquals(ButtonShapeKind.PILL, evidence.shapeKind)
        assertTrue("Expected contrast >= 1.60f, got ${evidence.contrastRatio}", evidence.contrastRatio >= 1.60f)
        assertTrue("Expected interior uniformity >= 0.65f, got ${evidence.interiorUniformity}", evidence.interiorUniformity >= 0.65f)
        assertTrue("Expected stroke continuity >= 0.55f, got ${evidence.edgeContinuity}", evidence.edgeContinuity >= 0.55f)

        val bounds = evidence.containerBounds
        assertNotNull(bounds)
        bounds!!
        assertTrue(abs(bounds.left - (roiOffsetX + outerPill.left)) <= 4)
        assertTrue(abs(bounds.top - (roiOffsetY + outerPill.top)) <= 4)
        assertTrue(abs(bounds.right - (roiOffsetX + outerPill.right)) <= 4)
        assertTrue(abs(bounds.bottom - (roiOffsetY + outerPill.bottom)) <= 4)
    }

    @Test
    fun detectsOutlinedDarkPillWithLightBorderOverDarkBackground() {
        val width = 220
        val height = 110
        val pixels = IntArray(width * height)
        fillRect(pixels, width, height, 0xFF1E1E1E.toInt())

        val outerPill = OcrRect(left = 38, top = 30, right = 182, bottom = 80)
        val innerPill = OcrRect(left = 40, top = 32, right = 180, bottom = 78)
        drawRoundedRect(pixels, width, height, outerPill, radius = 25f, color = 0xFF707070.toInt())
        drawRoundedRect(pixels, width, height, innerPill, radius = 23f, color = 0xFF1E1E1E.toInt())

        val textRect = OcrRect(left = 62, top = 43, right = 158, bottom = 67)
        drawSyntheticGlyphStrokes(pixels, width, textRect, 0xFFFFFFFF.toInt())

        val evidence = PixelButtonShapeAnalyzer.analyzeRoiPixels(
            pixels = pixels,
            roiWidth = width,
            roiHeight = height,
            textRectInRoi = textRect,
            roiOffsetX = 0,
            roiOffsetY = 0
        )

        assertTrue("Expected strong button shape for outlined dark pill", evidence.isStrongButtonShape)
        assertEquals(ButtonShapeKind.PILL, evidence.shapeKind)
        assertTrue(evidence.contrastRatio >= 1.60f)
    }

    @Test
    fun rejectsPlainBlackTextOnUniformWhiteBackgroundWithoutBorder() {
        val width = 220
        val height = 110
        val pixels = IntArray(width * height)
        fillRect(pixels, width, height, 0xFFFFFFFF.toInt())

        val textRect = OcrRect(left = 62, top = 43, right = 158, bottom = 67)
        drawSyntheticGlyphStrokes(pixels, width, textRect, 0xFF222222.toInt())

        val evidence = PixelButtonShapeAnalyzer.analyzeRoiPixels(
            pixels = pixels,
            roiWidth = width,
            roiHeight = height,
            textRectInRoi = textRect,
            roiOffsetX = 0,
            roiOffsetY = 0
        )

        assertFalse("Plain black text on white background without border must NOT be a button", evidence.isStrongButtonShape)
        assertFalse(evidence.hasDistinctContainer)
        assertEquals(ButtonShapeKind.NONE, evidence.shapeKind)
        assertNull(evidence.containerBounds)
    }

    private fun fillRect(pixels: IntArray, width: Int, height: Int, color: Int) {
        pixels.fill(color, 0, width * height)
    }

    private fun drawRoundedRect(
        pixels: IntArray,
        width: Int,
        height: Int,
        rect: OcrRect,
        radius: Float,
        color: Int
    ) {
        val clampedRadius = radius.coerceIn(0f, min(rect.width, rect.height) / 2f)
        val midX = (rect.left + rect.right - 1) / 2f
        val midY = (rect.top + rect.bottom - 1) / 2f
        val coreLeft = (rect.left + clampedRadius).coerceAtMost(midX)
        val coreRight = (rect.right - 1f - clampedRadius).coerceAtLeast(midX)
        val coreTop = (rect.top + clampedRadius).coerceAtMost(midY)
        val coreBottom = (rect.bottom - 1f - clampedRadius).coerceAtLeast(midY)
        val rSq = clampedRadius * clampedRadius

        for (y in rect.top.coerceAtLeast(0) until rect.bottom.coerceAtMost(height)) {
            val dy = when {
                y < coreTop -> coreTop - y
                y > coreBottom -> y - coreBottom
                else -> 0f
            }
            val rowOffset = y * width
            for (x in rect.left.coerceAtLeast(0) until rect.right.coerceAtMost(width)) {
                val dx = when {
                    x < coreLeft -> coreLeft - x
                    x > coreRight -> x - coreRight
                    else -> 0f
                }
                if (dx * dx + dy * dy <= rSq) {
                    pixels[rowOffset + x] = color
                }
            }
        }
    }

    private fun drawSyntheticGlyphStrokes(
        pixels: IntArray,
        width: Int,
        textRect: OcrRect,
        color: Int
    ) {
        val glyphSpacing = 12
        var gx = textRect.left + 2
        while (gx + 6 < textRect.right) {
            // Vertical stroke + top/middle/bottom horizontal bars to mimic Chinese/digit glyphs.
            for (y in (textRect.top + 2) until (textRect.bottom - 2)) {
                pixels[y * width + gx] = color
                pixels[y * width + gx + 1] = color
            }
            val midY = textRect.centerY
            for (x in gx until (gx + 7).coerceAtMost(textRect.right - 1)) {
                pixels[(textRect.top + 3) * width + x] = color
                pixels[midY * width + x] = color
                pixels[(textRect.bottom - 4) * width + x] = color
            }
            gx += glyphSpacing
        }
    }

    private fun fillNoisyPhotoTexture(pixels: IntArray, width: Int, height: Int) {
        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                var hash = (x * 73856093) xor (y * 19349663) xor ((x + y) * 83492791)
                hash = (hash xor (hash ushr 13)) * 1274126177
                hash = hash xor (hash ushr 16)
                val r = ((x * 2 + (hash and 0x7F)) and 0xFF)
                val g = ((y * 3 + ((hash ushr 8) and 0x7F)) and 0xFF)
                val b = (((x + y) + ((hash ushr 16) and 0x7F)) and 0xFF)
                pixels[rowOffset + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }
}
