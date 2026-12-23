package com.qingping.app.ocr

import android.graphics.Bitmap
import com.qingping.app.engine.ocr.OcrRect
import com.qingping.app.engine.ocr.OcrSkipDecisionEngine
import com.qingping.app.engine.ocr.OcrTextBlock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/**
 * Shared production OCR pass that runs full-frame recognition first and only performs a
 * 2x upscaled top-right corner crop pass when full-frame OCR finds strong on-screen ad disclosure
 * but misses small or low-contrast corner skip badges (e.g. bright text on a dark pill overlaid
 * near large display typography).
 *
 * Privacy and resource invariants:
 * - Strictly in-memory; never writes bitmaps or recognized text to disk or logs.
 * - Always recycles temporary crop/scaled bitmaps in `finally` with mid-inference cancellation handoff.
 */
object TopRightCornerOcrHelper {

    private const val CORNER_LEFT_RATIO = 0.56f
    private const val CORNER_TOP_RATIO = 0.02f
    private const val CORNER_BOTTOM_RATIO = 0.20f
    private const val MIN_CROP_DIM = 16
    private const val UPSCALE_FACTOR = 2

    /**
     * Runs full-frame OCR and conditionally appends top-right 2x corner-crop OCR blocks.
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
            recycleBitmapIfCancelled = recycleBitmapIfCancelled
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
        if (candidates.isNotEmpty() || !decisionEngine.hasStrongAdDisclosure(fullBlocks)) {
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
        var scaledHandedOffToRecognizer = false

        val cornerBlocks = try {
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

            try {
                recognizer.recognize(scaledCrop, recycleBitmapIfCancelled = true)
            } catch (ce: CancellationException) {
                scaledHandedOffToRecognizer = true
                if (recycleBitmapIfCancelled) {
                    safeRecycle(bitmap)
                }
                throw ce
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return fullBlocks
        } finally {
            if (crop != null && crop !== scaledCrop) {
                safeRecycle(crop)
            }
            if (!scaledHandedOffToRecognizer && scaledCrop != null) {
                safeRecycle(scaledCrop)
            }
        }

        if (cornerBlocks.isEmpty()) {
            return fullBlocks
        }

        var nextId = (fullBlocks.maxOfOrNull { it.id } ?: 0) + 1
        val merged = ArrayList<OcrTextBlock>(fullBlocks.size + cornerBlocks.size)
        merged.addAll(fullBlocks)

        for (block in cornerBlocks) {
            val b = block.bounds
            if (!b.isValid) continue
            val mappedLeft = (cropLeft + b.left / UPSCALE_FACTOR).coerceIn(0, width - 1)
            val mappedTop = (cropTop + b.top / UPSCALE_FACTOR).coerceIn(0, height - 1)
            val mappedRight = (cropLeft + (b.right + UPSCALE_FACTOR - 1) / UPSCALE_FACTOR)
                .coerceIn(mappedLeft + 1, width)
            val mappedBottom = (cropTop + (b.bottom + UPSCALE_FACTOR - 1) / UPSCALE_FACTOR)
                .coerceIn(mappedTop + 1, height)
            val mappedBounds = OcrRect(
                left = mappedLeft,
                top = mappedTop,
                right = mappedRight,
                bottom = mappedBottom
            )
            if (!mappedBounds.isValid) continue
            merged.add(
                OcrTextBlock(
                    id = nextId++,
                    text = block.text,
                    bounds = mappedBounds
                )
            )
        }

        return merged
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
