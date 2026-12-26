package com.qingping.app.ocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import com.qingping.app.engine.ocr.CandidateKind
import com.qingping.app.engine.ocr.OcrRect
import com.qingping.app.engine.ocr.OcrSkipDecisionEngine
import com.qingping.app.engine.ocr.OcrTextBlock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/**
 * Shared production OCR pass that runs full-frame recognition first and conditionally performs a
 * 2x upscaled top-right/top-center corner crop pass (with a lightweight contrast-boosted fallback
 * when the normal 2x crop finds no explicit skip text) when full-frame OCR misses or only
 * partially detects small or low-contrast corner skip badges (delegating retry eligibility to
 * [OcrSkipDecisionEngine.shouldRetryTopRightCornerCrop], which skips normal app, onboarding, and
 * protected screens).
 *
 * Privacy and resource invariants:
 * - Strictly in-memory; never writes bitmaps or recognized text to disk or logs.
 * - Always recycles temporary crop/scaled/contrast-boosted bitmaps in `finally` with mid-inference
 *   cancellation handoff.
 */
object TopRightCornerOcrHelper {

    private const val CORNER_LEFT_RATIO = 0.28f
    private const val CORNER_TOP_RATIO = 0.015f
    private const val CORNER_BOTTOM_RATIO = 0.22f
    private const val MIN_CROP_DIM = 16
    private const val UPSCALE_FACTOR = 2
    private const val CONTRAST_BOOST_SCALE = 1.8f
    private const val CONTRAST_BOOST_OFFSET = -200f

    /**
     * Runs full-frame OCR and conditionally appends top-right/top-center 2x corner-crop OCR blocks
     * (plus a contrast-boosted fallback pass if the normal 2x crop finds no explicit skip text).
     *
     * Ownership contract matches [LocalOcrRecognizer.recognize]:
     * - When [recycleBitmapIfCancelled] is true and a [CancellationException] is thrown at any
     *   point, [bitmap] is guaranteed to be recycled safely (either deferred by [recognizer] if
     *   cancelled during full-frame inference, or immediately if cancelled afterward).
     * - On normal return or non-cancellation exception, the caller retains ownership of [bitmap].
     */
    suspend fun recognizeWithCornerFallback(
        bitmap: Bitmap,
        recognizer: LocalOcrRecognizer,
        decisionEngine: OcrSkipDecisionEngine,
        recycleBitmapIfCancelled: Boolean = false
    ): List<OcrTextBlock> {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return emptyList()
        }

        val fullBlocks = recognizer.recognize(
            bitmap = bitmap,
            recycleBitmapIfCancelled = recycleBitmapIfCancelled,
            splashEngine = decisionEngine
        )

        if (!currentCoroutineContext().isActive) {
            if (recycleBitmapIfCancelled) {
                safeRecycle(bitmap)
            }
            throw CancellationException("OCR cancelled after full-frame recognition")
        }

        val width = bitmap.width
        val height = bitmap.height
        val candidates = decisionEngine.findSkipCandidates(fullBlocks, width, height)
        val hasStrongCandidate = candidates.any {
            it.kind == CandidateKind.EXPLICIT_AD_SKIP ||
                it.kind == CandidateKind.SKIP_WITH_COUNTDOWN
        }
        if (hasStrongCandidate || !decisionEngine.shouldRetryTopRightCornerCrop(fullBlocks, width, height)) {
            return fullBlocks
        }

        val cropLeft = (width * CORNER_LEFT_RATIO).toInt().coerceIn(0, (width - 1).coerceAtLeast(0))
        val cropTop = (height * CORNER_TOP_RATIO).toInt().coerceIn(0, (height - 1).coerceAtLeast(0))
        val cropRight = width
        val cropBottom = (height * CORNER_BOTTOM_RATIO).toInt().coerceIn(cropTop + 1, height)
        val cropWidth = cropRight - cropLeft
        val cropHeight = cropBottom - cropTop
        if (cropWidth < MIN_CROP_DIM || cropHeight < MIN_CROP_DIM) {
            return fullBlocks
        }

        var crop: Bitmap? = null
        var scaledCrop: Bitmap? = null
        var boostedCrop: Bitmap? = null
        var scaledHandedOffToRecognizer = false
        var boostedHandedOffToRecognizer = false

        val baseNextId = (fullBlocks.maxOfOrNull { it.id } ?: 0) + 1
        var mappedCornerBlocks: List<OcrTextBlock> = emptyList()
        var mappedBoostedBlocks: List<OcrTextBlock> = emptyList()

        try {
            crop = Bitmap.createBitmap(bitmap, cropLeft, cropTop, cropWidth, cropHeight)
            scaledCrop = Bitmap.createScaledBitmap(
                crop,
                cropWidth * UPSCALE_FACTOR,
                cropHeight * UPSCALE_FACTOR,
                true
            )
            if (crop !== scaledCrop) {
                safeRecycle(crop)
                crop = null
            }

            val cornerBlocks = try {
                recognizer.recognize(scaledCrop, recycleBitmapIfCancelled = true, splashEngine = decisionEngine)
            } catch (ce: CancellationException) {
                scaledHandedOffToRecognizer = true
                if (recycleBitmapIfCancelled) {
                    safeRecycle(bitmap)
                }
                throw ce
            }

            if (!currentCoroutineContext().isActive) {
                if (recycleBitmapIfCancelled) {
                    safeRecycle(bitmap)
                }
                throw CancellationException("OCR cancelled after 2x corner-crop recognition")
            }

            mappedCornerBlocks = mapCornerBlocks(
                cornerBlocks = cornerBlocks,
                cropLeft = cropLeft,
                cropTop = cropTop,
                screenWidth = width,
                screenHeight = height,
                startId = baseNextId
            )

            val cornerCandidates = decisionEngine.findSkipCandidates(mappedCornerBlocks, width, height)
            val needsContrastBoostFallback = cornerCandidates.none {
                it.kind != CandidateKind.BARE_COUNTDOWN
            }

            if (needsContrastBoostFallback) {
                boostedCrop = createContrastBoostedCopy(scaledCrop)
                safeRecycle(scaledCrop)
                scaledCrop = null

                if (!currentCoroutineContext().isActive) {
                    if (recycleBitmapIfCancelled) {
                        safeRecycle(bitmap)
                    }
                    throw CancellationException("OCR cancelled before contrast-boosted corner recognition")
                }

                val boostedRawBlocks = try {
                    recognizer.recognize(boostedCrop, recycleBitmapIfCancelled = true, splashEngine = decisionEngine)
                } catch (ce: CancellationException) {
                    boostedHandedOffToRecognizer = true
                    if (recycleBitmapIfCancelled) {
                        safeRecycle(bitmap)
                    }
                    throw ce
                }

                val boostedStartId = baseNextId + mappedCornerBlocks.size
                mappedBoostedBlocks = mapCornerBlocks(
                    cornerBlocks = boostedRawBlocks,
                    cropLeft = cropLeft,
                    cropTop = cropTop,
                    screenWidth = width,
                    screenHeight = height,
                    startId = boostedStartId
                )
            }
        } catch (ce: CancellationException) {
            if (recycleBitmapIfCancelled) {
                safeRecycle(bitmap)
            }
            throw ce
        } catch (_: Throwable) {
            return if (mappedCornerBlocks.isEmpty()) fullBlocks else fullBlocks + mappedCornerBlocks
        } finally {
            if (crop != null && crop !== scaledCrop) {
                safeRecycle(crop)
            }
            if (!scaledHandedOffToRecognizer && scaledCrop != null) {
                safeRecycle(scaledCrop)
            }
            if (!boostedHandedOffToRecognizer && boostedCrop != null) {
                safeRecycle(boostedCrop)
            }
        }

        if (mappedCornerBlocks.isEmpty() && mappedBoostedBlocks.isEmpty()) {
            return fullBlocks
        }

        val boostedCandidates = if (mappedBoostedBlocks.isEmpty()) {
            emptyList()
        } else {
            decisionEngine.findSkipCandidates(mappedBoostedBlocks, width, height)
        }

        if (boostedCandidates.isEmpty()) {
            return if (mappedCornerBlocks.isEmpty()) fullBlocks else fullBlocks + mappedCornerBlocks
        }

        val cornerCandidates = if (mappedCornerBlocks.isEmpty()) {
            emptyList()
        } else {
            decisionEngine.findSkipCandidates(mappedCornerBlocks, width, height)
        }
        val boostedHasStrongCandidate = boostedCandidates.any {
            it.kind == CandidateKind.EXPLICIT_AD_SKIP ||
                it.kind == CandidateKind.SKIP_WITH_COUNTDOWN
        }

        return when {
            cornerCandidates.isEmpty() || boostedHasStrongCandidate -> {
                fullBlocks + mappedBoostedBlocks
            }

            else -> {
                val merged = ArrayList<OcrTextBlock>(
                    fullBlocks.size + mappedCornerBlocks.size + mappedBoostedBlocks.size
                )
                merged.addAll(fullBlocks)
                merged.addAll(mappedCornerBlocks)
                merged.addAll(mappedBoostedBlocks)
                merged
            }
        }
    }

    private fun mapCornerBlocks(
        cornerBlocks: List<OcrTextBlock>,
        cropLeft: Int,
        cropTop: Int,
        screenWidth: Int,
        screenHeight: Int,
        startId: Int
    ): List<OcrTextBlock> {
        if (cornerBlocks.isEmpty()) return emptyList()
        var nextId = startId
        val mapped = ArrayList<OcrTextBlock>(cornerBlocks.size)
        for (block in cornerBlocks) {
            val b = block.bounds
            if (!b.isValid) continue
            val mappedLeft = (cropLeft + b.left / UPSCALE_FACTOR).coerceIn(0, screenWidth - 1)
            val mappedTop = (cropTop + b.top / UPSCALE_FACTOR).coerceIn(0, screenHeight - 1)
            val mappedRight = (cropLeft + (b.right + UPSCALE_FACTOR - 1) / UPSCALE_FACTOR)
                .coerceIn(mappedLeft + 1, screenWidth)
            val mappedBottom = (cropTop + (b.bottom + UPSCALE_FACTOR - 1) / UPSCALE_FACTOR)
                .coerceIn(mappedTop + 1, screenHeight)
            val mappedBounds = OcrRect(
                left = mappedLeft,
                top = mappedTop,
                right = mappedRight,
                bottom = mappedBottom
            )
            if (!mappedBounds.isValid) continue
            mapped.add(
                OcrTextBlock(
                    id = nextId++,
                    text = block.text,
                    bounds = mappedBounds
                )
            )
        }
        return mapped
    }

    private fun createContrastBoostedCopy(source: Bitmap): Bitmap {
        val output = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(output)
            val colorMatrix = ColorMatrix(
                floatArrayOf(
                    CONTRAST_BOOST_SCALE, 0f, 0f, 0f, CONTRAST_BOOST_OFFSET,
                    0f, CONTRAST_BOOST_SCALE, 0f, 0f, CONTRAST_BOOST_OFFSET,
                    0f, 0f, CONTRAST_BOOST_SCALE, 0f, CONTRAST_BOOST_OFFSET,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = ColorMatrixColorFilter(colorMatrix)
            }
            canvas.drawBitmap(source, 0f, 0f, paint)
            return output
        } catch (t: Throwable) {
            safeRecycle(output)
            throw t
        }
    }

    private fun safeRecycle(bitmap: Bitmap) {
        if (!bitmap.isRecycled) {
            try {
                bitmap.recycle()
            } catch (_: Throwable) {
            }
        }
    }
}
