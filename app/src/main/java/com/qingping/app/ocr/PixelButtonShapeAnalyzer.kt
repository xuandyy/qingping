package com.qingping.app.ocr

import android.graphics.Bitmap
import com.qingping.app.engine.ocr.ButtonShapeEvidence
import com.qingping.app.engine.ocr.ButtonShapeKind
import com.qingping.app.engine.ocr.OcrRect
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure in-memory pixel analyzer that inspects a tight ROI around an OCR candidate
 * to determine whether the text sits inside a distinct button container
 * (pill, rounded rectangle, or circular badge) rather than directly over raw page content.
 *
 * Privacy invariant: never retains [Bitmap] references, never writes to disk, and never logs content.
 */
object PixelButtonShapeAnalyzer {

    private const val MIN_ROI_DIM = 8
    private const val MIN_CONTAINER_WIDTH = 14
    private const val MIN_CONTAINER_HEIGHT = 12
    private const val MIN_ASPECT_RATIO = 0.65f
    private const val MAX_ASPECT_RATIO = 6.5f
    private const val MIN_PRELIMINARY_CONTRAST = 1.18f
    private const val MIN_PRELIMINARY_COLOR_DIST = 26f
    private const val MIN_EFFECTIVE_CONTRAST = 1.45f
    private const val MIN_INTERIOR_UNIFORMITY = 0.62f
    private const val MIN_EDGE_CONTINUITY = 0.55f
    private const val MIN_VALID_PERIMETER_PROBES = 12
    private const val PERIMETER_PROBE_COUNT = 32
    private const val DIAG_RADIUS_FACTOR = 0.29289323f // 1 - 1 / sqrt(2)
    private const val PROGRESS_RING_ANGLE_COUNT = 32
    private const val PROGRESS_RING_MIN_VALID_ANGLES = 16
    private const val PROGRESS_RING_MIN_HIT_RATIO = 0.18f
    private const val PROGRESS_RING_MIN_COLOR_DIST = 45f
    private const val PROGRESS_RING_MIN_SEGMENT_DIST = 30f
    private const val PROGRESS_RING_ACCENT_MIN_CHROMA = 65
    private const val PROGRESS_RING_ACCENT_MIN_COLOR_DIST = 38f
    private const val PROGRESS_RING_ACCENT_MIN_SEGMENT_DIST = 28f
    private const val OUTLINED_MAX_BG_CONTRAST = 1.25f
    private const val OUTLINED_MAX_BG_DIST = 24f
    private const val OUTLINED_MIN_RIDGE_DIST = 12f
    private const val OUTLINED_MIN_STROKE_DIST = 11f
    private const val OUTLINED_MAX_OUTER_DIST = 18f
    private const val OUTLINED_MAX_RIDGE_THICKNESS = 7
    private const val OUTLINED_MIN_STROKE_CONTINUITY = 0.55f
    private const val OUTLINED_MIN_INTERIOR_UNIFORMITY = 0.72f
    private const val OUTLINED_MIN_REPORTED_CONTRAST = 1.60f

    private val EMPTY_EVIDENCE = ButtonShapeEvidence(
        shapeKind = ButtonShapeKind.NONE,
        hasDistinctContainer = false,
        contrastRatio = 1f,
        interiorUniformity = 0f,
        edgeContinuity = 0f,
        containerBounds = null,
        hasProgressRing = false
    )

    private val SRGB_LUT = FloatArray(256) { index ->
        val c = index / 255f
        if (c <= 0.04045f) {
            c / 12.92f
        } else {
            ((c + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()
        }
    }

    /**
     * Reads only a small ROI around [candidateBounds] from [bitmap] into a local pixel buffer
     * and analyzes whether a distinct button container encloses the text.
     */
    fun analyzeCandidate(bitmap: Bitmap, candidateBounds: OcrRect): ButtonShapeEvidence {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0 || !candidateBounds.isValid) {
            return EMPTY_EVIDENCE
        }

        val horizontalMargin = max(
            48,
            min(140, max((candidateBounds.height * 2.2f).toInt(), (candidateBounds.width * 0.65f).toInt()))
        )
        val verticalMargin = max(36, min(100, (candidateBounds.height * 1.8f).toInt()))

        val roiLeft = (candidateBounds.left - horizontalMargin).coerceIn(0, bitmap.width - 1)
        val roiTop = (candidateBounds.top - verticalMargin).coerceIn(0, bitmap.height - 1)
        val roiRight = (candidateBounds.right + horizontalMargin).coerceIn(roiLeft + 1, bitmap.width)
        val roiBottom = (candidateBounds.bottom + verticalMargin).coerceIn(roiTop + 1, bitmap.height)

        val roiWidth = roiRight - roiLeft
        val roiHeight = roiBottom - roiTop
        if (roiWidth < MIN_ROI_DIM || roiHeight < MIN_ROI_DIM) {
            return EMPTY_EVIDENCE
        }

        val pixels = IntArray(roiWidth * roiHeight)
        bitmap.getPixels(pixels, 0, roiWidth, roiLeft, roiTop, roiWidth, roiHeight)

        val textRectInRoi = OcrRect(
            left = (candidateBounds.left - roiLeft).coerceIn(0, roiWidth - 1),
            top = (candidateBounds.top - roiTop).coerceIn(0, roiHeight - 1),
            right = (candidateBounds.right - roiLeft).coerceIn(1, roiWidth),
            bottom = (candidateBounds.bottom - roiTop).coerceIn(1, roiHeight)
        )

        return analyzeRoiPixels(
            pixels = pixels,
            roiWidth = roiWidth,
            roiHeight = roiHeight,
            textRectInRoi = textRectInRoi,
            roiOffsetX = roiLeft,
            roiOffsetY = roiTop,
            bitmapWidth = bitmap.width,
            bitmapHeight = bitmap.height
        )
    }

    /**
     * Pure JVM-testable pixel analysis on an ARGB [IntArray] representing a cropped ROI.
     */
    fun analyzeRoiPixels(
        pixels: IntArray,
        roiWidth: Int,
        roiHeight: Int,
        textRectInRoi: OcrRect,
        roiOffsetX: Int,
        roiOffsetY: Int,
        bitmapWidth: Int = 0,
        bitmapHeight: Int = 0
    ): ButtonShapeEvidence {
        if (roiWidth < MIN_ROI_DIM || roiHeight < MIN_ROI_DIM || pixels.size < roiWidth * roiHeight) {
            return EMPTY_EVIDENCE
        }

        val clampedText = OcrRect(
            left = textRectInRoi.left.coerceIn(0, roiWidth - 1),
            top = textRectInRoi.top.coerceIn(0, roiHeight - 1),
            right = textRectInRoi.right.coerceIn(1, roiWidth),
            bottom = textRectInRoi.bottom.coerceIn(1, roiHeight)
        )
        if (!clampedText.isValid || clampedText.width < 2 || clampedText.height < 2) {
            return EMPTY_EVIDENCE
        }

        // 1. Estimate outer background reference using the median color & luminance of the ROI border ring.
        val outerBg = sampleOuterRingMedian(pixels, roiWidth, roiHeight, clampedText)
            ?: return EMPTY_EVIDENCE

        // 2. Estimate candidate container interior fill around and inside the text box.
        val fillColor = estimateContainerFillColor(pixels, roiWidth, roiHeight, clampedText)
            ?: return EMPTY_EVIDENCE

        // 3. Measure raw luminance contrast and RGB color distance against outer background.
        val rawContrast = luminanceContrast(outerBg.luminance, fillColor.luminance)
        val bgFillDist = rgbDistance(
            outerBg.r, outerBg.g, outerBg.b,
            fillColor.r, fillColor.g, fillColor.b
        )
        val eligibleForOutlined = rawContrast < OUTLINED_MAX_BG_CONTRAST && bgFillDist < OUTLINED_MAX_BG_DIST
        if (rawContrast < MIN_PRELIMINARY_CONTRAST && bgFillDist < MIN_PRELIMINARY_COLOR_DIST) {
            if (eligibleForOutlined) {
                detectOutlinedContainer(
                    pixels = pixels,
                    roiWidth = roiWidth,
                    roiHeight = roiHeight,
                    textRect = clampedText,
                    fill = fillColor,
                    outerBg = outerBg,
                    roiOffsetX = roiOffsetX,
                    roiOffsetY = roiOffsetY,
                    bitmapWidth = bitmapWidth,
                    bitmapHeight = bitmapHeight
                )?.let { return it }
            }
            return noButton(contrastRatio = rawContrast)
        }

        // 4. Walk outward in 4 directions from the text box to find the estimated container boundary.
        val fillTolerance = (bgFillDist * 0.42f).coerceIn(18f, 38f)
        val containerInRoi = traceContainerBounds(
            pixels = pixels,
            roiWidth = roiWidth,
            roiHeight = roiHeight,
            textRect = clampedText,
            fill = fillColor,
            fillTolerance = fillTolerance
        )

        // 5. Verify container compactness (contains text, not flush to ROI edges, plausible aspect ratio).
        if (!isCompactContainer(
                container = containerInRoi,
                textRect = clampedText,
                roiWidth = roiWidth,
                roiHeight = roiHeight,
                roiOffsetX = roiOffsetX,
                roiOffsetY = roiOffsetY,
                bitmapWidth = bitmapWidth,
                bitmapHeight = bitmapHeight
            )
        ) {
            if (eligibleForOutlined) {
                detectOutlinedContainer(
                    pixels = pixels,
                    roiWidth = roiWidth,
                    roiHeight = roiHeight,
                    textRect = clampedText,
                    fill = fillColor,
                    outerBg = outerBg,
                    roiOffsetX = roiOffsetX,
                    roiOffsetY = roiOffsetY,
                    bitmapWidth = bitmapWidth,
                    bitmapHeight = bitmapHeight
                )?.let { return it }
            }
            return noButton(contrastRatio = rawContrast)
        }

        val aspectRatio = containerInRoi.width.toFloat() / containerInRoi.height.toFloat()

        // 6. Inspect the 4 corners to estimate corner rounding and detect circular/pill cutouts.
        val cornerMetrics = inspectCorners(
            pixels = pixels,
            roiWidth = roiWidth,
            container = containerInRoi,
            fill = fillColor,
            outerBg = outerBg,
            fillTolerance = fillTolerance
        )

        // 7. Compute interior uniformity (excluding high-contrast text strokes inside textRect).
        val interiorUniformity = computeInteriorUniformity(
            pixels = pixels,
            roiWidth = roiWidth,
            container = containerInRoi,
            textRect = clampedText,
            fill = fillColor,
            fillTolerance = fillTolerance,
            cornerRadius = cornerMetrics.estimatedRadius
        )

        // 8. Compute perimeter edge continuity along the detected contour.
        val edgeContinuity = computeEdgeContinuity(
            pixels = pixels,
            roiWidth = roiWidth,
            roiHeight = roiHeight,
            container = containerInRoi,
            fill = fillColor,
            fillTolerance = fillTolerance,
            cornerRadius = cornerMetrics.estimatedRadius
        )

        // 9. Apply equal-luminance color-distance fallback only when interior is uniform and bordered.
        val effectiveContrast = if (
            interiorUniformity >= MIN_INTERIOR_UNIFORMITY &&
            edgeContinuity >= MIN_EDGE_CONTINUITY &&
            bgFillDist >= 32f
        ) {
            val chromaContrast = 1f + (bgFillDist / 38f).coerceAtMost(4.5f)
            max(rawContrast, chromaContrast)
        } else {
            rawContrast
        }

        if (
            effectiveContrast < MIN_EFFECTIVE_CONTRAST ||
            interiorUniformity < MIN_INTERIOR_UNIFORMITY ||
            edgeContinuity < MIN_EDGE_CONTINUITY
        ) {
            if (eligibleForOutlined) {
                detectOutlinedContainer(
                    pixels = pixels,
                    roiWidth = roiWidth,
                    roiHeight = roiHeight,
                    textRect = clampedText,
                    fill = fillColor,
                    outerBg = outerBg,
                    roiOffsetX = roiOffsetX,
                    roiOffsetY = roiOffsetY,
                    bitmapWidth = bitmapWidth,
                    bitmapHeight = bitmapHeight
                )?.let { return it }
            }
            return noButton(
                contrastRatio = rawContrast,
                interiorUniformity = interiorUniformity,
                edgeContinuity = edgeContinuity
            )
        }

        // 10. Classify container shape from corner cutouts and aspect ratio.
        val shapeKind = classifyShape(
            aspectRatio = aspectRatio,
            roundedCornerCount = cornerMetrics.roundedCornerCount,
            radiusRatio = cornerMetrics.radiusRatio,
            interiorUniformity = interiorUniformity,
            edgeContinuity = edgeContinuity
        )
        if (shapeKind == ButtonShapeKind.NONE) {
            return noButton(
                contrastRatio = effectiveContrast,
                interiorUniformity = interiorUniformity,
                edgeContinuity = edgeContinuity
            )
        }

        // 11. Detect circular progress-ring stroke around compact circular / near-square countdown badges.
        val hasProgressRing = if (
            shapeKind == ButtonShapeKind.CIRCLE ||
            (shapeKind == ButtonShapeKind.ROUNDED_RECT && aspectRatio in 0.72f..1.38f)
        ) {
            detectProgressRing(
                pixels = pixels,
                roiWidth = roiWidth,
                roiHeight = roiHeight,
                container = containerInRoi,
                fill = fillColor,
                outerBg = outerBg
            )
        } else {
            false
        }

        val containerScreenBounds = OcrRect(
            left = containerInRoi.left + roiOffsetX,
            top = containerInRoi.top + roiOffsetY,
            right = containerInRoi.right + roiOffsetX,
            bottom = containerInRoi.bottom + roiOffsetY
        )

        return ButtonShapeEvidence(
            shapeKind = shapeKind,
            hasDistinctContainer = true,
            contrastRatio = effectiveContrast,
            interiorUniformity = interiorUniformity,
            edgeContinuity = edgeContinuity,
            containerBounds = containerScreenBounds,
            hasProgressRing = hasProgressRing
        )
    }

    /**
     * Detects an outlined/stroked container whose interior fill matches the surrounding background
     * (e.g., white pill with thin gray border on a white footer, or dark pill with light outline on
     * a dark background). Plain text without a continuous enclosing border ridge returns null.
     */
    private fun detectOutlinedContainer(
        pixels: IntArray,
        roiWidth: Int,
        roiHeight: Int,
        textRect: OcrRect,
        fill: RgbColor,
        outerBg: RgbColor,
        roiOffsetX: Int,
        roiOffsetY: Int,
        bitmapWidth: Int,
        bitmapHeight: Int
    ): ButtonShapeEvidence? {
        val offsets = floatArrayOf(-0.25f, -0.125f, 0f, 0.125f, 0.25f)
        val leftHits = IntArray(offsets.size)
        val rightHits = IntArray(offsets.size)
        val topHits = IntArray(offsets.size)
        val bottomHits = IntArray(offsets.size)
        val thicknesses = IntArray(offsets.size * 4)
        var leftCount = 0
        var rightCount = 0
        var topCount = 0
        var bottomCount = 0
        var thicknessCount = 0

        val maxHorizScan = max(textRect.width, 80)
        val maxVertScan = max(textRect.height * 2, 60)

        for (i in offsets.indices) {
            val scanY = (textRect.centerY + (textRect.height * offsets[i]).roundToInt())
                .coerceIn(0, roiHeight - 1)

            findBorderRidgeAlongRay(
                pixels = pixels,
                roiWidth = roiWidth,
                roiHeight = roiHeight,
                startX = textRect.left - 1,
                startY = scanY,
                dx = -1,
                dy = 0,
                maxSteps = min(textRect.left, maxHorizScan),
                fill = fill,
                outerBg = outerBg
            )?.let { hit ->
                leftHits[leftCount++] = textRect.left - 1 - hit.outerStep
                thicknesses[thicknessCount++] = hit.thickness
            }

            findBorderRidgeAlongRay(
                pixels = pixels,
                roiWidth = roiWidth,
                roiHeight = roiHeight,
                startX = textRect.right,
                startY = scanY,
                dx = 1,
                dy = 0,
                maxSteps = min(roiWidth - textRect.right, maxHorizScan),
                fill = fill,
                outerBg = outerBg
            )?.let { hit ->
                rightHits[rightCount++] = textRect.right + hit.outerStep + 1
                thicknesses[thicknessCount++] = hit.thickness
            }

            val scanX = (textRect.centerX + (textRect.width * offsets[i]).roundToInt())
                .coerceIn(0, roiWidth - 1)

            findBorderRidgeAlongRay(
                pixels = pixels,
                roiWidth = roiWidth,
                roiHeight = roiHeight,
                startX = scanX,
                startY = textRect.top - 1,
                dx = 0,
                dy = -1,
                maxSteps = min(textRect.top, maxVertScan),
                fill = fill,
                outerBg = outerBg
            )?.let { hit ->
                topHits[topCount++] = textRect.top - 1 - hit.outerStep
                thicknesses[thicknessCount++] = hit.thickness
            }

            findBorderRidgeAlongRay(
                pixels = pixels,
                roiWidth = roiWidth,
                roiHeight = roiHeight,
                startX = scanX,
                startY = textRect.bottom,
                dx = 0,
                dy = 1,
                maxSteps = min(roiHeight - textRect.bottom, maxVertScan),
                fill = fill,
                outerBg = outerBg
            )?.let { hit ->
                bottomHits[bottomCount++] = textRect.bottom + hit.outerStep + 1
                thicknesses[thicknessCount++] = hit.thickness
            }
        }

        if (leftCount < 3 || rightCount < 3 || topCount < 3 || bottomCount < 3) {
            return null
        }

        val containerInRoi = OcrRect(
            left = min(textRect.left, medianInt(leftHits, leftCount)).coerceIn(0, roiWidth - 1),
            top = min(textRect.top, medianInt(topHits, topCount)).coerceIn(0, roiHeight - 1),
            right = max(textRect.right, medianInt(rightHits, rightCount)).coerceIn(1, roiWidth),
            bottom = max(textRect.bottom, medianInt(bottomHits, bottomCount)).coerceIn(1, roiHeight)
        )

        if (!isCompactContainer(
                container = containerInRoi,
                textRect = textRect,
                roiWidth = roiWidth,
                roiHeight = roiHeight,
                roiOffsetX = roiOffsetX,
                roiOffsetY = roiOffsetY,
                bitmapWidth = bitmapWidth,
                bitmapHeight = bitmapHeight
            )
        ) {
            return null
        }

        val cornerMetrics = inspectOutlinedCorners(
            pixels = pixels,
            roiWidth = roiWidth,
            container = containerInRoi,
            fill = fill,
            outerBg = outerBg
        )

        val medianThickness = if (thicknessCount > 0) {
            medianInt(thicknesses, thicknessCount).coerceIn(1, OUTLINED_MAX_RIDGE_THICKNESS)
        } else {
            2
        }
        val innerRect = OcrRect(
            left = (containerInRoi.left + medianThickness).coerceAtMost(containerInRoi.centerX),
            top = (containerInRoi.top + medianThickness).coerceAtMost(containerInRoi.centerY),
            right = (containerInRoi.right - medianThickness).coerceAtLeast(containerInRoi.centerX + 1),
            bottom = (containerInRoi.bottom - medianThickness).coerceAtLeast(containerInRoi.centerY + 1)
        )
        val interiorUniformity = if (innerRect.width >= 4 && innerRect.height >= 4) {
            computeInteriorUniformity(
                pixels = pixels,
                roiWidth = roiWidth,
                container = innerRect,
                textRect = textRect,
                fill = fill,
                fillTolerance = 22f,
                cornerRadius = (cornerMetrics.estimatedRadius - medianThickness).coerceAtLeast(0f)
            )
        } else {
            0f
        }

        val perimeterMetrics = measureOutlinedPerimeter(
            pixels = pixels,
            roiWidth = roiWidth,
            roiHeight = roiHeight,
            container = containerInRoi,
            textRect = textRect,
            fill = fill,
            cornerRadius = cornerMetrics.estimatedRadius
        )

        val strokeContinuity = perimeterMetrics.strokeContinuity
        if (strokeContinuity < OUTLINED_MIN_STROKE_CONTINUITY ||
            interiorUniformity < OUTLINED_MIN_INTERIOR_UNIFORMITY
        ) {
            return null
        }

        val aspectRatio = containerInRoi.width.toFloat() / containerInRoi.height.toFloat()
        val shapeKind = classifyShape(
            aspectRatio = aspectRatio,
            roundedCornerCount = cornerMetrics.roundedCornerCount,
            radiusRatio = cornerMetrics.radiusRatio,
            interiorUniformity = interiorUniformity,
            edgeContinuity = strokeContinuity
        )
        if (shapeKind == ButtonShapeKind.NONE) {
            return null
        }

        val containerScreenBounds = OcrRect(
            left = containerInRoi.left + roiOffsetX,
            top = containerInRoi.top + roiOffsetY,
            right = containerInRoi.right + roiOffsetX,
            bottom = containerInRoi.bottom + roiOffsetY
        )

        return ButtonShapeEvidence(
            shapeKind = shapeKind,
            hasDistinctContainer = true,
            contrastRatio = max(OUTLINED_MIN_REPORTED_CONTRAST, perimeterMetrics.borderContrast),
            interiorUniformity = interiorUniformity,
            edgeContinuity = strokeContinuity,
            containerBounds = containerScreenBounds,
            hasProgressRing = false
        )
    }

    private fun findBorderRidgeAlongRay(
        pixels: IntArray,
        roiWidth: Int,
        roiHeight: Int,
        startX: Int,
        startY: Int,
        dx: Int,
        dy: Int,
        maxSteps: Int,
        fill: RgbColor,
        outerBg: RgbColor
    ): RidgeHit? {
        if (maxSteps <= 1) return null
        var step = 0
        while (step < maxSteps) {
            val x = startX + dx * step
            val y = startY + dy * step
            if (x !in 0 until roiWidth || y !in 0 until roiHeight) return null
            val argb = pixels[y * roiWidth + x]
            val distFill = rgbDistance(argb, fill)
            val distOuter = rgbDistance(argb, outerBg)
            if (distFill >= OUTLINED_MIN_RIDGE_DIST && distOuter >= OUTLINED_MIN_RIDGE_DIST) {
                var endStep = step
                while (endStep + 1 < maxSteps && (endStep - step + 1) <= OUTLINED_MAX_RIDGE_THICKNESS) {
                    val nx = startX + dx * (endStep + 1)
                    val ny = startY + dy * (endStep + 1)
                    if (nx !in 0 until roiWidth || ny !in 0 until roiHeight) break
                    val nextArgb = pixels[ny * roiWidth + nx]
                    if (rgbDistance(nextArgb, fill) >= OUTLINED_MIN_STROKE_DIST &&
                        rgbDistance(nextArgb, outerBg) >= OUTLINED_MIN_STROKE_DIST
                    ) {
                        endStep++
                    } else {
                        break
                    }
                }
                val thickness = endStep - step + 1
                if (thickness > OUTLINED_MAX_RIDGE_THICKNESS) {
                    return null
                }
                // Verify thin ridge returns to outer background within 1..3px outside the stroke
                var returnsToOuter = false
                for (after in 1..3) {
                    val ox = startX + dx * (endStep + after)
                    val oy = startY + dy * (endStep + after)
                    if (ox !in 0 until roiWidth || oy !in 0 until roiHeight) break
                    if (rgbDistance(pixels[oy * roiWidth + ox], outerBg) <= OUTLINED_MAX_OUTER_DIST) {
                        returnsToOuter = true
                        break
                    }
                }
                if (returnsToOuter) {
                    return RidgeHit(outerStep = endStep, thickness = thickness)
                }
                return null
            }
            step++
        }
        return null
    }

    private fun inspectOutlinedCorners(
        pixels: IntArray,
        roiWidth: Int,
        container: OcrRect,
        fill: RgbColor,
        outerBg: RgbColor
    ): CornerMetrics {
        val minDim = min(container.width, container.height)
        val halfMinDim = minDim / 2f
        val maxSteps = (minDim * 0.36f).roundToInt().coerceAtLeast(1)

        val startsX = intArrayOf(container.left, container.right - 1, container.left, container.right - 1)
        val startsY = intArrayOf(container.top, container.top, container.bottom - 1, container.bottom - 1)
        val dirsX = intArrayOf(1, -1, 1, -1)
        val dirsY = intArrayOf(1, 1, -1, -1)

        val cutouts = IntArray(4)
        var roundedCornerCount = 0

        for (c in 0 until 4) {
            val sx = startsX[c]
            val sy = startsY[c]
            var firstStrokeStep = maxSteps
            for (step in 0..maxSteps) {
                val px = sx + dirsX[c] * step
                val py = sy + dirsY[c] * step
                val argb = pixels[py * roiWidth + px]
                if (rgbDistance(argb, fill) >= OUTLINED_MIN_STROKE_DIST &&
                    rgbDistance(argb, outerBg) >= OUTLINED_MIN_STROKE_DIST
                ) {
                    firstStrokeStep = step
                    break
                }
            }
            if (firstStrokeStep >= 2) {
                roundedCornerCount++
            }
            cutouts[c] = firstStrokeStep
        }

        val medianCutout = medianInt(cutouts, 4)
        val estimatedRadius = if (medianCutout <= 0) {
            0f
        } else {
            ((medianCutout - 0.5f) / DIAG_RADIUS_FACTOR).coerceIn(0f, halfMinDim)
        }
        val radiusRatio = if (halfMinDim > 0f) (estimatedRadius / halfMinDim).coerceIn(0f, 1f) else 0f

        return CornerMetrics(
            roundedCornerCount = roundedCornerCount,
            estimatedRadius = estimatedRadius,
            radiusRatio = radiusRatio
        )
    }

    private fun measureOutlinedPerimeter(
        pixels: IntArray,
        roiWidth: Int,
        roiHeight: Int,
        container: OcrRect,
        textRect: OcrRect,
        fill: RgbColor,
        cornerRadius: Float
    ): OutlinedPerimeterMetrics {
        val x0 = container.left.toFloat()
        val x1 = (container.right - 1).toFloat()
        val y0 = container.top.toFloat()
        val y1 = (container.bottom - 1).toFloat()
        val w = (x1 - x0).coerceAtLeast(1f)
        val h = (y1 - y0).coerceAtLeast(1f)
        val r = cornerRadius.coerceIn(0f, min(w, h) / 2f)

        val topLen = (w - 2f * r).coerceAtLeast(0f)
        val sideLen = (h - 2f * r).coerceAtLeast(0f)
        val arcLen = (PI.toFloat() * 0.5f) * r
        val totalPerimeter = 2f * topLen + 2f * sideLen + 4f * arcLen
        if (totalPerimeter <= 1f) return OutlinedPerimeterMetrics(0f, 1f)

        var validProbes = 0
        var hitProbes = 0
        val contrasts = FloatArray(PERIMETER_PROBE_COUNT)

        for (i in 0 until PERIMETER_PROBE_COUNT) {
            val s = (i + 0.5f) * totalPerimeter / PERIMETER_PROBE_COUNT
            val px: Float
            val py: Float
            val nx: Float
            val ny: Float

            if (s < topLen) {
                px = x0 + r + s
                py = y0
                nx = 0f
                ny = -1f
            } else if (s < topLen + arcLen) {
                val angle = -PI.toFloat() * 0.5f + ((s - topLen) / arcLen) * (PI.toFloat() * 0.5f)
                nx = cos(angle)
                ny = sin(angle)
                px = (x1 - r) + nx * r
                py = (y0 + r) + ny * r
            } else if (s < topLen + arcLen + sideLen) {
                px = x1
                py = y0 + r + (s - topLen - arcLen)
                nx = 1f
                ny = 0f
            } else if (s < topLen + 2f * arcLen + sideLen) {
                val angle = ((s - topLen - arcLen - sideLen) / arcLen) * (PI.toFloat() * 0.5f)
                nx = cos(angle)
                ny = sin(angle)
                px = (x1 - r) + nx * r
                py = (y1 - r) + ny * r
            } else if (s < 2f * topLen + 2f * arcLen + sideLen) {
                px = x1 - r - (s - topLen - 2f * arcLen - sideLen)
                py = y1
                nx = 0f
                ny = 1f
            } else if (s < 2f * topLen + 3f * arcLen + sideLen) {
                val angle = PI.toFloat() * 0.5f +
                    ((s - 2f * topLen - 2f * arcLen - sideLen) / arcLen) * (PI.toFloat() * 0.5f)
                nx = cos(angle)
                ny = sin(angle)
                px = (x0 + r) + nx * r
                py = (y1 - r) + ny * r
            } else if (s < 2f * topLen + 3f * arcLen + 2f * sideLen) {
                px = x0
                py = y1 - r - (s - 2f * topLen - 3f * arcLen - sideLen)
                nx = -1f
                ny = 0f
            } else {
                val d = (s - 2f * topLen - 3f * arcLen - 2f * sideLen).coerceIn(0f, arcLen)
                val angle = PI.toFloat() + (if (arcLen > 0f) (d / arcLen) * (PI.toFloat() * 0.5f) else 0f)
                nx = cos(angle)
                ny = sin(angle)
                px = (x0 + r) + nx * r
                py = (y0 + r) + ny * r
            }

            val bxi = px.roundToInt()
            val byi = py.roundToInt()
            if (bxi !in 0 until roiWidth || byi !in 0 until roiHeight) {
                continue
            }
            validProbes++

            var bestProbeContrast = 0f
            for (dr in -3..3) {
                val sx = (px + nx * dr).roundToInt()
                val sy = (py + ny * dr).roundToInt()
                if (sx !in 0 until roiWidth || sy !in 0 until roiHeight) continue
                if (sx in textRect.left until textRect.right && sy in textRect.top until textRect.bottom) {
                    continue
                }
                val argb = pixels[sy * roiWidth + sx]
                val distFill = rgbDistance(argb, fill)
                if (distFill >= OUTLINED_MIN_STROKE_DIST) {
                    val lumContrast = luminanceContrast(pixelLuminance(argb), fill.luminance)
                    val chromaContrast = 1f + (distFill / 38f).coerceAtMost(4.5f)
                    bestProbeContrast = max(bestProbeContrast, max(lumContrast, chromaContrast))
                }
            }
            if (bestProbeContrast > 0f) {
                contrasts[hitProbes++] = bestProbeContrast
            }
        }

        if (validProbes < MIN_VALID_PERIMETER_PROBES || hitProbes == 0) {
            return OutlinedPerimeterMetrics(0f, 1f)
        }
        val strokeContinuity = hitProbes.toFloat() / validProbes.toFloat()
        val medianContrast = medianFloat(contrasts, hitProbes)
        return OutlinedPerimeterMetrics(strokeContinuity, medianContrast)
    }

    private fun sampleOuterRingMedian(
        pixels: IntArray,
        roiWidth: Int,
        roiHeight: Int,
        textRect: OcrRect
    ): RgbColor? {
        val ringThickness = max(2, min(4, min(roiWidth, roiHeight) / 10))
        val estimatedCount = 2 * ringThickness * (roiWidth + roiHeight)
        val rs = IntArray(estimatedCount)
        val gs = IntArray(estimatedCount)
        val bs = IntArray(estimatedCount)
        val lums = FloatArray(estimatedCount)
        var count = 0

        for (y in 0 until roiHeight) {
            val rowOffset = y * roiWidth
            val isTopOrBottomBand = y < ringThickness || y >= roiHeight - ringThickness
            for (x in 0 until roiWidth) {
                val isBorder = isTopOrBottomBand || x < ringThickness || x >= roiWidth - ringThickness
                if (!isBorder) continue
                if (x >= textRect.left && x < textRect.right && y >= textRect.top && y < textRect.bottom) {
                    continue
                }
                val argb = pixels[rowOffset + x]
                val r = red(argb)
                val g = green(argb)
                val b = blue(argb)
                if (count < rs.size) {
                    rs[count] = r
                    gs[count] = g
                    bs[count] = b
                    lums[count] = relativeLuminance(r, g, b)
                    count++
                }
            }
        }

        if (count == 0) return null
        val medR = medianInt(rs, count)
        val medG = medianInt(gs, count)
        val medB = medianInt(bs, count)
        val medLum = medianFloat(lums, count)
        return RgbColor(medR, medG, medB, medLum)
    }

    private fun estimateContainerFillColor(
        pixels: IntArray,
        roiWidth: Int,
        roiHeight: Int,
        textRect: OcrRect
    ): RgbColor? {
        val pad = max(2, min(5, min(textRect.width, textRect.height) / 5))
        val sampleLeft = (textRect.left - pad).coerceAtLeast(0)
        val sampleTop = (textRect.top - pad).coerceAtLeast(0)
        val sampleRight = (textRect.right + pad).coerceAtMost(roiWidth)
        val sampleBottom = (textRect.bottom + pad).coerceAtMost(roiHeight)

        // 8x8x8 quantized RGB histogram (512 bins). Inner ring outside text strokes gets 2x weight.
        val histogram = IntArray(512)
        var totalSamples = 0
        for (y in sampleTop until sampleBottom) {
            val rowOffset = y * roiWidth
            val yInText = y >= textRect.top && y < textRect.bottom
            for (x in sampleLeft until sampleRight) {
                val insideText = yInText && x >= textRect.left && x < textRect.right
                val weight = if (insideText) 1 else 2
                val argb = pixels[rowOffset + x]
                val bin = ((red(argb) ushr 5) shl 6) or ((green(argb) ushr 5) shl 3) or (blue(argb) ushr 5)
                histogram[bin] += weight
                totalSamples++
            }
        }

        if (totalSamples == 0) return null

        // Score each bin using its 3x3x3 neighborhood so colors near bin boundaries do not split.
        var bestBin = 0
        var bestScore = -1
        for (rBin in 0 until 8) {
            for (gBin in 0 until 8) {
                for (bBin in 0 until 8) {
                    val centerBin = (rBin shl 6) or (gBin shl 3) or bBin
                    if (histogram[centerBin] == 0) continue
                    var score = histogram[centerBin] * 2
                    for (dr in -1..1) {
                        val nr = rBin + dr
                        if (nr !in 0..7) continue
                        for (dg in -1..1) {
                            val ng = gBin + dg
                            if (ng !in 0..7) continue
                            for (db in -1..1) {
                                val nb = bBin + db
                                if (nb !in 0..7 || (dr == 0 && dg == 0 && db == 0)) continue
                                score += histogram[(nr shl 6) or (ng shl 3) or nb]
                            }
                        }
                    }
                    if (score > bestScore) {
                        bestScore = score
                        bestBin = centerBin
                    }
                }
            }
        }

        val approxR = ((bestBin ushr 6) and 0x7) * 32 + 16
        val approxG = ((bestBin ushr 3) and 0x7) * 32 + 16
        val approxB = (bestBin and 0x7) * 32 + 16

        // Refine exact fill color using the median of sampled pixels near the modal bin.
        val rs = IntArray(totalSamples)
        val gs = IntArray(totalSamples)
        val bs = IntArray(totalSamples)
        var matched = 0
        for (y in sampleTop until sampleBottom) {
            val rowOffset = y * roiWidth
            for (x in sampleLeft until sampleRight) {
                val argb = pixels[rowOffset + x]
                val r = red(argb)
                val g = green(argb)
                val b = blue(argb)
                if (rgbDistance(r, g, b, approxR, approxG, approxB) <= 34f) {
                    rs[matched] = r
                    gs[matched] = g
                    bs[matched] = b
                    matched++
                }
            }
        }

        if (matched == 0) {
            return RgbColor(approxR, approxG, approxB, relativeLuminance(approxR, approxG, approxB))
        }
        val medR = medianInt(rs, matched)
        val medG = medianInt(gs, matched)
        val medB = medianInt(bs, matched)
        return RgbColor(medR, medG, medB, relativeLuminance(medR, medG, medB))
    }

    private fun traceContainerBounds(
        pixels: IntArray,
        roiWidth: Int,
        roiHeight: Int,
        textRect: OcrRect,
        fill: RgbColor,
        fillTolerance: Float
    ): OcrRect {
        val offsets = floatArrayOf(-0.25f, -0.125f, 0f, 0.125f, 0.25f)
        val leftHits = IntArray(offsets.size)
        val rightHits = IntArray(offsets.size)
        val topHits = IntArray(offsets.size)
        val bottomHits = IntArray(offsets.size)

        for (i in offsets.indices) {
            val scanY = (textRect.centerY + (textRect.height * offsets[i]).roundToInt())
                .coerceIn(0, roiHeight - 1)
            val rowOffset = scanY * roiWidth

            var lastLeft = textRect.left
            var nonFillRun = 0
            for (x in (textRect.left - 1) downTo 0) {
                if (matchesFill(pixels[rowOffset + x], fill, fillTolerance)) {
                    lastLeft = x
                    nonFillRun = 0
                } else {
                    nonFillRun++
                    if (nonFillRun >= 2) break
                }
            }
            leftHits[i] = lastLeft

            var lastRight = textRect.right - 1
            nonFillRun = 0
            for (x in textRect.right until roiWidth) {
                if (matchesFill(pixels[rowOffset + x], fill, fillTolerance)) {
                    lastRight = x
                    nonFillRun = 0
                } else {
                    nonFillRun++
                    if (nonFillRun >= 2) break
                }
            }
            rightHits[i] = lastRight + 1

            val scanX = (textRect.centerX + (textRect.width * offsets[i]).roundToInt())
                .coerceIn(0, roiWidth - 1)

            var lastTop = textRect.top
            nonFillRun = 0
            for (y in (textRect.top - 1) downTo 0) {
                if (matchesFill(pixels[y * roiWidth + scanX], fill, fillTolerance)) {
                    lastTop = y
                    nonFillRun = 0
                } else {
                    nonFillRun++
                    if (nonFillRun >= 2) break
                }
            }
            topHits[i] = lastTop

            var lastBottom = textRect.bottom - 1
            nonFillRun = 0
            for (y in textRect.bottom until roiHeight) {
                if (matchesFill(pixels[y * roiWidth + scanX], fill, fillTolerance)) {
                    lastBottom = y
                    nonFillRun = 0
                } else {
                    nonFillRun++
                    if (nonFillRun >= 2) break
                }
            }
            bottomHits[i] = lastBottom + 1
        }

        val left = min(textRect.left, medianInt(leftHits, leftHits.size))
        val right = max(textRect.right, medianInt(rightHits, rightHits.size))
        val top = min(textRect.top, medianInt(topHits, topHits.size))
        val bottom = max(textRect.bottom, medianInt(bottomHits, bottomHits.size))
        return OcrRect(left = left, top = top, right = right, bottom = bottom)
    }

    private fun isCompactContainer(
        container: OcrRect,
        textRect: OcrRect,
        roiWidth: Int,
        roiHeight: Int,
        roiOffsetX: Int,
        roiOffsetY: Int,
        bitmapWidth: Int,
        bitmapHeight: Int
    ): Boolean {
        if (!container.isValid) return false
        if (container.width < MIN_CONTAINER_WIDTH || container.height < MIN_CONTAINER_HEIGHT) {
            return false
        }

        val maxAllowedWidth = max(textRect.width + 180, textRect.width * 4)
        val maxAllowedHeight = max(textRect.height + 140, textRect.height * 5)
        if (container.width > maxAllowedWidth || container.height > maxAllowedHeight) {
            return false
        }

        val flushLeft = container.left <= 1
        val flushRight = container.right >= roiWidth - 1
        val flushTop = container.top <= 1
        val flushBottom = container.bottom >= roiHeight - 1

        // Always reject full-width horizontal bands or full-height vertical bands.
        if ((flushLeft && flushRight) || (flushTop && flushBottom)) {
            return false
        }

        // Ignore flush edges that are caused purely by the ROI hitting the screen boundary.
        val atScreenLeft = bitmapWidth > 0 && roiOffsetX <= 0
        val atScreenRight = bitmapWidth > 0 && roiOffsetX + roiWidth >= bitmapWidth
        val atScreenTop = bitmapHeight > 0 && roiOffsetY <= 0
        val atScreenBottom = bitmapHeight > 0 && roiOffsetY + roiHeight >= bitmapHeight

        val nonScreenFlushCount = (if (flushLeft && !atScreenLeft) 1 else 0) +
            (if (flushRight && !atScreenRight) 1 else 0) +
            (if (flushTop && !atScreenTop) 1 else 0) +
            (if (flushBottom && !atScreenBottom) 1 else 0)

        if (nonScreenFlushCount >= 3) {
            return false
        }

        val aspectRatio = container.width.toFloat() / container.height.toFloat()
        return aspectRatio in MIN_ASPECT_RATIO..MAX_ASPECT_RATIO
    }

    private fun inspectCorners(
        pixels: IntArray,
        roiWidth: Int,
        container: OcrRect,
        fill: RgbColor,
        outerBg: RgbColor,
        fillTolerance: Float
    ): CornerMetrics {
        val minDim = min(container.width, container.height)
        val halfMinDim = minDim / 2f
        val maxSteps = (minDim * 0.36f).roundToInt().coerceAtLeast(1)

        val startsX = intArrayOf(container.left, container.right - 1, container.left, container.right - 1)
        val startsY = intArrayOf(container.top, container.top, container.bottom - 1, container.bottom - 1)
        val dirsX = intArrayOf(1, -1, 1, -1)
        val dirsY = intArrayOf(1, 1, -1, -1)

        val cutouts = IntArray(4)
        var roundedCornerCount = 0

        for (c in 0 until 4) {
            val sx = startsX[c]
            val sy = startsY[c]
            val cornerPixel = pixels[sy * roiWidth + sx]
            val distToFill = rgbDistance(cornerPixel, fill)
            val distToBg = rgbDistance(cornerPixel, outerBg)

            if (distToFill > fillTolerance && (distToBg < distToFill * 1.15f || distToFill > fillTolerance * 1.35f)) {
                roundedCornerCount++
            }

            var firstFillStep = maxSteps
            for (step in 0..maxSteps) {
                val px = sx + dirsX[c] * step
                val py = sy + dirsY[c] * step
                if (matchesFill(pixels[py * roiWidth + px], fill, fillTolerance * 1.1f)) {
                    firstFillStep = step
                    break
                }
            }
            cutouts[c] = firstFillStep
        }

        val medianCutout = medianInt(cutouts, 4)
        val estimatedRadius = if (medianCutout <= 0) {
            0f
        } else {
            ((medianCutout - 0.5f) / DIAG_RADIUS_FACTOR).coerceIn(0f, halfMinDim)
        }
        val radiusRatio = if (halfMinDim > 0f) (estimatedRadius / halfMinDim).coerceIn(0f, 1f) else 0f

        return CornerMetrics(
            roundedCornerCount = roundedCornerCount,
            estimatedRadius = estimatedRadius,
            radiusRatio = radiusRatio
        )
    }

    private fun computeInteriorUniformity(
        pixels: IntArray,
        roiWidth: Int,
        container: OcrRect,
        textRect: OcrRect,
        fill: RgbColor,
        fillTolerance: Float,
        cornerRadius: Float
    ): Float {
        val inset = max(1, min(2, min(container.width, container.height) / 12))
        val il = container.left + inset
        val ir = container.right - inset
        val it = container.top + inset
        val ib = container.bottom - inset
        if (ir <= il || ib <= it) return 0f

        val innerW = (ir - il).toFloat()
        val innerH = (ib - it).toFloat()
        val r = (cornerRadius - inset).coerceIn(0f, min(innerW, innerH) / 2f)
        val midX = (il + ir - 1) / 2f
        val midY = (it + ib - 1) / 2f
        val coreLeft = (il + r).coerceAtMost(midX)
        val coreRight = (ir - 1f - r).coerceAtLeast(midX)
        val coreTop = (it + r).coerceAtMost(midY)
        val coreBottom = (ib - 1f - r).coerceAtLeast(midY)
        val rSq = r * r

        val strokeLeft = textRect.left - 1
        val strokeRight = textRect.right + 1
        val strokeTop = textRect.top - 1
        val strokeBottom = textRect.bottom + 1
        val maxExcludedStrokes = ((textRect.width * textRect.height) * 0.55f).toInt()

        var totalConsidered = 0
        var matchingFill = 0
        var excludedStrokes = 0

        for (y in it until ib) {
            val rowOffset = y * roiWidth
            val dy = when {
                y < coreTop -> coreTop - y
                y > coreBottom -> y - coreBottom
                else -> 0f
            }
            val yInStrokeBox = y in strokeTop until strokeBottom

            for (x in il until ir) {
                val dx = when {
                    x < coreLeft -> coreLeft - x
                    x > coreRight -> x - coreRight
                    else -> 0f
                }
                if (dx * dx + dy * dy > rSq + 0.5f) continue

                val argb = pixels[rowOffset + x]
                val dist = rgbDistance(argb, fill)
                if (dist <= fillTolerance * 1.15f) {
                    matchingFill++
                    totalConsidered++
                } else {
                    val inStrokeBox = yInStrokeBox && x in strokeLeft until strokeRight
                    val isLikelyTextStroke = inStrokeBox &&
                        excludedStrokes < maxExcludedStrokes &&
                        (dist >= 65f || luminanceContrast(pixelLuminance(argb), fill.luminance) >= 2.1f)
                    if (isLikelyTextStroke) {
                        excludedStrokes++
                    } else {
                        totalConsidered++
                    }
                }
            }
        }

        if (totalConsidered == 0) return 0f
        return matchingFill.toFloat() / totalConsidered.toFloat()
    }

    private fun computeEdgeContinuity(
        pixels: IntArray,
        roiWidth: Int,
        roiHeight: Int,
        container: OcrRect,
        fill: RgbColor,
        fillTolerance: Float,
        cornerRadius: Float
    ): Float {
        val x0 = container.left.toFloat()
        val x1 = (container.right - 1).toFloat()
        val y0 = container.top.toFloat()
        val y1 = (container.bottom - 1).toFloat()
        val w = (x1 - x0).coerceAtLeast(1f)
        val h = (y1 - y0).coerceAtLeast(1f)
        val r = cornerRadius.coerceIn(0f, min(w, h) / 2f)

        val topLen = (w - 2f * r).coerceAtLeast(0f)
        val sideLen = (h - 2f * r).coerceAtLeast(0f)
        val arcLen = (PI.toFloat() * 0.5f) * r
        val totalPerimeter = 2f * topLen + 2f * sideLen + 4f * arcLen
        if (totalPerimeter <= 1f) return 0f

        val inStep = min(2.5f, min(w, h) * 0.18f).coerceAtLeast(1.5f)
        val outStep = 3.0f
        val edgeJumpMin = max(22f, fillTolerance * 0.9f)

        var validProbes = 0
        var cleanTransitions = 0

        for (i in 0 until PERIMETER_PROBE_COUNT) {
            var s = (i + 0.5f) * totalPerimeter / PERIMETER_PROBE_COUNT
            val px: Float
            val py: Float
            val nx: Float
            val ny: Float

            if (s < topLen) {
                // Top straight edge
                px = x0 + r + s
                py = y0
                nx = 0f
                ny = -1f
            } else if (s < topLen + arcLen) {
                // Top-right corner arc (-PI/2 -> 0)
                val angle = -PI.toFloat() * 0.5f + ((s - topLen) / arcLen) * (PI.toFloat() * 0.5f)
                nx = cos(angle)
                ny = sin(angle)
                px = (x1 - r) + nx * r
                py = (y0 + r) + ny * r
            } else if (s < topLen + arcLen + sideLen) {
                // Right straight edge
                px = x1
                py = y0 + r + (s - topLen - arcLen)
                nx = 1f
                ny = 0f
            } else if (s < topLen + 2f * arcLen + sideLen) {
                // Bottom-right corner arc (0 -> PI/2)
                val angle = ((s - topLen - arcLen - sideLen) / arcLen) * (PI.toFloat() * 0.5f)
                nx = cos(angle)
                ny = sin(angle)
                px = (x1 - r) + nx * r
                py = (y1 - r) + ny * r
            } else if (s < 2f * topLen + 2f * arcLen + sideLen) {
                // Bottom straight edge
                px = x1 - r - (s - topLen - 2f * arcLen - sideLen)
                py = y1
                nx = 0f
                ny = 1f
            } else if (s < 2f * topLen + 3f * arcLen + sideLen) {
                // Bottom-left corner arc (PI/2 -> PI)
                val angle = PI.toFloat() * 0.5f +
                    ((s - 2f * topLen - 2f * arcLen - sideLen) / arcLen) * (PI.toFloat() * 0.5f)
                nx = cos(angle)
                ny = sin(angle)
                px = (x0 + r) + nx * r
                py = (y1 - r) + ny * r
            } else if (s < 2f * topLen + 3f * arcLen + 2f * sideLen) {
                // Left straight edge
                px = x0
                py = y1 - r - (s - 2f * topLen - 3f * arcLen - sideLen)
                nx = -1f
                ny = 0f
            } else {
                // Top-left corner arc (PI -> 3*PI/2)
                val d = (s - 2f * topLen - 3f * arcLen - 2f * sideLen).coerceIn(0f, arcLen)
                val angle = PI.toFloat() + (if (arcLen > 0f) (d / arcLen) * (PI.toFloat() * 0.5f) else 0f)
                nx = cos(angle)
                ny = sin(angle)
                px = (x0 + r) + nx * r
                py = (y0 + r) + ny * r
            }

            val inX = (px - nx * inStep).roundToInt().coerceIn(0, roiWidth - 1)
            val inY = (py - ny * inStep).roundToInt().coerceIn(0, roiHeight - 1)
            val outX = (px + nx * outStep).roundToInt()
            val outY = (py + ny * outStep).roundToInt()

            if (outX !in 0 until roiWidth || outY !in 0 until roiHeight) {
                continue
            }
            validProbes++

            val inPixel = pixels[inY * roiWidth + inX]
            val outPixel = pixels[outY * roiWidth + outX]

            val insideMatchesFill = rgbDistance(inPixel, fill) <= fillTolerance * 1.25f
            val outsideDiffersFill = rgbDistance(outPixel, fill) > fillTolerance * 0.85f
            val transitionJump = rgbDistance(inPixel, outPixel) >= edgeJumpMin ||
                luminanceContrast(pixelLuminance(inPixel), pixelLuminance(outPixel)) >= 1.28f

            if (insideMatchesFill && outsideDiffersFill && transitionJump) {
                cleanTransitions++
            }
        }

        if (validProbes < MIN_VALID_PERIMETER_PROBES) return 0f
        return cleanTransitions.toFloat() / validProbes.toFloat()
    }

    private fun classifyShape(
        aspectRatio: Float,
        roundedCornerCount: Int,
        radiusRatio: Float,
        interiorUniformity: Float,
        edgeContinuity: Float
    ): ButtonShapeKind {
        return when {
            roundedCornerCount >= 3 && aspectRatio in 0.72f..1.38f && radiusRatio >= 0.50f ->
                ButtonShapeKind.CIRCLE
            roundedCornerCount >= 3 && aspectRatio >= 1.45f && radiusRatio >= 0.60f ->
                ButtonShapeKind.PILL
            roundedCornerCount >= 2 || (edgeContinuity >= 0.72f && interiorUniformity >= 0.72f) ->
                ButtonShapeKind.ROUNDED_RECT
            else -> ButtonShapeKind.NONE
        }
    }

    private fun detectProgressRing(
        pixels: IntArray,
        roiWidth: Int,
        roiHeight: Int,
        container: OcrRect,
        fill: RgbColor,
        outerBg: RgbColor
    ): Boolean {
        val cx = (container.left + container.right - 1) / 2f
        val cy = (container.top + container.bottom - 1) / 2f
        val rx = container.width / 2f
        val ry = container.height / 2f
        val avgR = (rx + ry) * 0.5f
        if (avgR < 8f) return false

        val localOuterOffset = max(8, (avgR * 0.18f).roundToInt().coerceAtMost(14))
        var validAngles = 0
        var ringHitAngles = 0

        for (i in 0 until PROGRESS_RING_ANGLE_COUNT) {
            val angle = i * (2.0 * PI / PROGRESS_RING_ANGLE_COUNT)
            val cosA = cos(angle).toFloat()
            val sinA = sin(angle).toFloat()
            val bx = cx + rx * cosA
            val by = cy + ry * sinA
            val bxi = bx.roundToInt()
            val byi = by.roundToInt()
            if (bxi !in 0 until roiWidth || byi !in 0 until roiHeight) {
                continue
            }
            validAngles++

            val lox = (bx + cosA * localOuterOffset).roundToInt()
            val loy = (by + sinA * localOuterOffset).roundToInt()
            val localOuter = if (lox in 0 until roiWidth && loy in 0 until roiHeight) {
                rgbFromPixel(pixels[loy * roiWidth + lox])
            } else {
                null
            }

            var angleHasRingStroke = false
            for (dr in -4..4) {
                val sx = (bx + cosA * dr).roundToInt()
                val sy = (by + sinA * dr).roundToInt()
                if (sx !in 0 until roiWidth || sy !in 0 until roiHeight) continue

                val argb = pixels[sy * roiWidth + sx]
                val r = red(argb)
                val g = green(argb)
                val b = blue(argb)

                val distFill = rgbDistance(r, g, b, fill.r, fill.g, fill.b)
                val distOuter = rgbDistance(r, g, b, outerBg.r, outerBg.g, outerBg.b)
                val distSeg = distanceToRgbSegment(r, g, b, fill, outerBg)
                val chroma = max(r, max(g, b)) - min(r, min(g, b))

                val isCrispBorder = distFill >= PROGRESS_RING_MIN_COLOR_DIST &&
                    distOuter >= PROGRESS_RING_MIN_COLOR_DIST &&
                    distSeg >= PROGRESS_RING_MIN_SEGMENT_DIST
                val isAccentArc = chroma >= PROGRESS_RING_ACCENT_MIN_CHROMA &&
                    distFill >= PROGRESS_RING_ACCENT_MIN_COLOR_DIST &&
                    distOuter >= PROGRESS_RING_ACCENT_MIN_COLOR_DIST &&
                    distSeg >= PROGRESS_RING_ACCENT_MIN_SEGMENT_DIST

                if (!isCrispBorder && !isAccentArc) continue

                val differsFromLocalOuter = localOuter == null || (
                    rgbDistance(r, g, b, localOuter.r, localOuter.g, localOuter.b) >= 35f &&
                        distanceToRgbSegment(r, g, b, fill, localOuter) >= 24f
                    )
                if (differsFromLocalOuter) {
                    angleHasRingStroke = true
                    break
                }
            }

            if (angleHasRingStroke) {
                ringHitAngles++
            }
        }

        if (validAngles < PROGRESS_RING_MIN_VALID_ANGLES) return false
        return ringHitAngles.toFloat() / validAngles.toFloat() >= PROGRESS_RING_MIN_HIT_RATIO
    }

    private fun rgbFromPixel(argb: Int): RgbColor {
        val r = red(argb)
        val g = green(argb)
        val b = blue(argb)
        return RgbColor(r, g, b, relativeLuminance(r, g, b))
    }

    /**
     * Distance from RGB point (r, g, b) to the line segment connecting [a] and [b].
     * Anti-aliased transition pixels between interior fill and outer background lie directly on
     * this segment (distance ~0), whereas a distinct ring stroke deviates strongly off the segment.
     */
    private fun distanceToRgbSegment(r: Int, g: Int, b: Int, a: RgbColor, bColor: RgbColor): Float {
        val vr = (bColor.r - a.r).toFloat()
        val vg = (bColor.g - a.g).toFloat()
        val vb = (bColor.b - a.b).toFloat()
        val wr = (r - a.r).toFloat()
        val wg = (g - a.g).toFloat()
        val wb = (b - a.b).toFloat()
        val lenSq = vr * vr + vg * vg + vb * vb
        val t = if (lenSq > 0.001f) {
            ((wr * vr + wg * vg + wb * vb) / lenSq).coerceIn(0f, 1f)
        } else {
            0f
        }
        val cr = a.r + t * vr
        val cg = a.g + t * vg
        val cb = a.b + t * vb
        val dr = r - cr
        val dg = g - cg
        val db = b - cb
        return sqrt((dr * dr + dg * dg + db * db) / 3f)
    }

    private fun noButton(
        contrastRatio: Float,
        interiorUniformity: Float = 0f,
        edgeContinuity: Float = 0f
    ): ButtonShapeEvidence {
        return ButtonShapeEvidence(
            shapeKind = ButtonShapeKind.NONE,
            hasDistinctContainer = false,
            contrastRatio = contrastRatio,
            interiorUniformity = interiorUniformity,
            edgeContinuity = edgeContinuity,
            containerBounds = null
        )
    }

    private fun matchesFill(argb: Int, fill: RgbColor, tolerance: Float): Boolean {
        return rgbDistance(argb, fill) <= tolerance
    }

    private fun red(argb: Int): Int = (argb ushr 16) and 0xFF
    private fun green(argb: Int): Int = (argb ushr 8) and 0xFF
    private fun blue(argb: Int): Int = argb and 0xFF

    private fun relativeLuminance(r: Int, g: Int, b: Int): Float {
        return 0.2126f * SRGB_LUT[r] + 0.7152f * SRGB_LUT[g] + 0.0722f * SRGB_LUT[b]
    }

    private fun pixelLuminance(argb: Int): Float {
        return relativeLuminance(red(argb), green(argb), blue(argb))
    }

    private fun luminanceContrast(l1: Float, l2: Float): Float {
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05f) / (darker + 0.05f)
    }

    private fun rgbDistance(r1: Int, g1: Int, b1: Int, r2: Int, g2: Int, b2: Int): Float {
        val dr = (r1 - r2).toFloat()
        val dg = (g1 - g2).toFloat()
        val db = (b1 - b2).toFloat()
        return sqrt((dr * dr + dg * dg + db * db) / 3f)
    }

    private fun rgbDistance(argb: Int, color: RgbColor): Float {
        return rgbDistance(red(argb), green(argb), blue(argb), color.r, color.g, color.b)
    }

    private fun rgbDistance(argb1: Int, argb2: Int): Float {
        return rgbDistance(
            red(argb1), green(argb1), blue(argb1),
            red(argb2), green(argb2), blue(argb2)
        )
    }

    private fun medianInt(values: IntArray, count: Int): Int {
        val copy = values.copyOf(count)
        copy.sort()
        return copy[count / 2]
    }

    private fun medianFloat(values: FloatArray, count: Int): Float {
        val copy = values.copyOf(count)
        copy.sort()
        return copy[count / 2]
    }

    private data class RgbColor(
        val r: Int,
        val g: Int,
        val b: Int,
        val luminance: Float
    )

    private data class CornerMetrics(
        val roundedCornerCount: Int,
        val estimatedRadius: Float,
        val radiusRatio: Float
    )

    private data class RidgeHit(
        val outerStep: Int,
        val thickness: Int
    )

    private data class OutlinedPerimeterMetrics(
        val strokeContinuity: Float,
        val borderContrast: Float
    )
}
