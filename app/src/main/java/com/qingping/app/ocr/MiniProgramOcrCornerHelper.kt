package com.qingping.app.ocr

import android.graphics.Bitmap
import com.qingping.app.engine.ocr.OcrRect
import com.qingping.app.engine.ocr.OcrTextBlock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/**
 * Mini-program OCR pass that runs full-frame recognition (for screen-wide protected-UI vetoes
 * and general text context) followed by a 2x upscaled top-left corner crop pass targeting the
 * mini-program ad header cluster (leaving the top-right mini-program exit capsule untouched).
 *
 * Privacy and resource invariants:
 * - Strictly in-memory; never writes bitmaps or recognized text to disk or logs.
 * - Always recycles temporary crop/scaled bitmaps in `finally` with mid-inference cancellation handoff.
 */
object MiniProgramOcrCornerHelper {

    internal const val CORNER_LEFT_RATIO = 0f
    internal const val CORNER_TOP_RATIO = 0.02f
    internal const val CORNER_RIGHT_RATIO = 0.48f
    internal const val CORNER_BOTTOM_RATIO = 0.24f
    private const val MIN_CROP_DIM = 16
    internal const val UPSCALE_FACTOR = 2

    private const val OVERLAP_MIN_AREA_RATIO = 0.50f
    private const val OVERLAP_IOU_RATIO = 0.35f
    private const val CROP_CONTAINMENT_TOLERANCE_PX = 4

    /**
     * Runs full-frame OCR and merges blocks from a 2x upscaled top-left corner crop pass.
     *
     * Ownership contract matches [LocalOcrRecognizer.recognize]:
     * - When [recycleBitmapIfCancelled] is true and a [CancellationException] is thrown at any
     *   point, [bitmap] is guaranteed to be recycled safely (either deferred by [recognizer] if
     *   cancelled during full-frame inference, or immediately if cancelled afterward).
     * - On normal return or non-cancellation exception, the caller retains ownership of [bitmap].
     */
    suspend fun recognizeWithTopLeftCorner(
        bitmap: Bitmap,
        recognizer: LocalOcrRecognizer,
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
        val cropBounds = computeTopLeftCropBounds(width, height) ?: return fullBlocks

        var crop: Bitmap? = null
        var scaledCrop: Bitmap? = null
        var scaledHandedOffToRecognizer = false

        val cornerBlocks = try {
            crop = Bitmap.createBitmap(
                bitmap,
                cropBounds.left,
                cropBounds.top,
                cropBounds.width,
                cropBounds.height
            )
            scaledCrop = Bitmap.createScaledBitmap(
                crop,
                cropBounds.width * UPSCALE_FACTOR,
                cropBounds.height * UPSCALE_FACTOR,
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

        val mappedCornerBlocks = mapCornerBlocksToFullScreen(
            cornerBlocks = cornerBlocks,
            cropBounds = cropBounds,
            fullWidth = width,
            fullHeight = height,
            upscaleFactor = UPSCALE_FACTOR
        )
        return mergeFullAndCornerBlocks(
            fullBlocks = fullBlocks,
            mappedCornerBlocks = mappedCornerBlocks,
            cropBounds = cropBounds
        )
    }

    internal fun computeTopLeftCropBounds(width: Int, height: Int): OcrRect? {
        if (width <= 0 || height <= 0) return null
        val cropLeft = (width * CORNER_LEFT_RATIO).toInt().coerceIn(0, (width - 1).coerceAtLeast(0))
        val cropTop = (height * CORNER_TOP_RATIO).toInt().coerceIn(0, (height - 1).coerceAtLeast(0))
        val cropRight = (width * CORNER_RIGHT_RATIO).toInt().coerceIn(cropLeft + 1, width)
        val cropBottom = (height * CORNER_BOTTOM_RATIO).toInt().coerceIn(cropTop + 1, height)
        val cropWidth = cropRight - cropLeft
        val cropHeight = cropBottom - cropTop
        if (cropWidth < MIN_CROP_DIM || cropHeight < MIN_CROP_DIM) return null
        return OcrRect(cropLeft, cropTop, cropRight, cropBottom)
    }

    internal fun mapCornerBlocksToFullScreen(
        cornerBlocks: List<OcrTextBlock>,
        cropBounds: OcrRect,
        fullWidth: Int,
        fullHeight: Int,
        upscaleFactor: Int = UPSCALE_FACTOR
    ): List<OcrTextBlock> {
        if (cornerBlocks.isEmpty() || fullWidth <= 0 || fullHeight <= 0 || upscaleFactor <= 0) {
            return emptyList()
        }
        val mapped = ArrayList<OcrTextBlock>(cornerBlocks.size)
        for (block in cornerBlocks) {
            val b = block.bounds
            if (!b.isValid) continue
            val mappedLeft = (cropBounds.left + b.left / upscaleFactor).coerceIn(0, fullWidth - 1)
            val mappedTop = (cropBounds.top + b.top / upscaleFactor).coerceIn(0, fullHeight - 1)
            val mappedRight = (cropBounds.left + (b.right + upscaleFactor - 1) / upscaleFactor)
                .coerceIn(mappedLeft + 1, fullWidth)
            val mappedBottom = (cropBounds.top + (b.bottom + upscaleFactor - 1) / upscaleFactor)
                .coerceIn(mappedTop + 1, fullHeight)
            val mappedBounds = OcrRect(
                left = mappedLeft,
                top = mappedTop,
                right = mappedRight,
                bottom = mappedBottom
            )
            if (!mappedBounds.isValid) continue
            mapped.add(
                OcrTextBlock(
                    id = block.id,
                    text = block.text,
                    bounds = mappedBounds
                )
            )
        }
        return mapped
    }

    /**
     * Merges [fullBlocks] and [mappedCornerBlocks], deduplicating overlapping detections inside
     * [cropBounds]. Blocks extending outside [cropBounds] are always preserved untouched so
     * clipped boundary detections never erase protected-UI text.
     */
    internal fun mergeFullAndCornerBlocks(
        fullBlocks: List<OcrTextBlock>,
        mappedCornerBlocks: List<OcrTextBlock>,
        cropBounds: OcrRect
    ): List<OcrTextBlock> {
        if (mappedCornerBlocks.isEmpty()) return fullBlocks

        val merged = ArrayList<OcrTextBlock>(fullBlocks.size + mappedCornerBlocks.size)
        val supersededCornerIndices = HashSet<Int>()

        for (full in fullBlocks) {
            val overlappingCornerIndices = mappedCornerIndicesOverlapping(full.bounds, mappedCornerBlocks)
            if (overlappingCornerIndices.isEmpty()) {
                merged.add(full)
                continue
            }

            val fullyInsideCrop = isContainedInCrop(full.bounds, cropBounds)
            if (!fullyInsideCrop) {
                // Full-frame block straddles crop edge: preserve full-frame block and drop clipped duplicates.
                merged.add(full)
                for (idx in overlappingCornerIndices) {
                    supersededCornerIndices.add(idx)
                }
                continue
            }

            // Inside crop: if corner pass split the region into 2+ clean blocks or produced a
            // higher-resolution detection at the same spot, prefer corner blocks; otherwise dedup.
            if (overlappingCornerIndices.size == 1) {
                val cornerIdx = overlappingCornerIndices.first()
                val corner = mappedCornerBlocks[cornerIdx]
                val fullNorm = compactLower(full.text)
                val cornerNorm = compactLower(corner.text)
                if (fullNorm == cornerNorm) {
                    // Identical text: keep full-frame block, skip duplicate corner block.
                    merged.add(full)
                    supersededCornerIndices.add(cornerIdx)
                } else if (fullNorm.length > cornerNorm.length && fullNorm.contains(cornerNorm)) {
                    // Full-frame captured strictly more text than corner crop: keep full-frame.
                    merged.add(full)
                    supersededCornerIndices.add(cornerIdx)
                }
                // Otherwise let the higher-resolution 2x corner block replace the full-frame block.
            }
            // When overlappingCornerIndices.size >= 2, the 2x corner crop split a merged full-frame
            // line into distinct tokens (e.g. "广告" + "跳过 3s"), so let the corner blocks replace it.
        }

        var nextId = (merged.maxOfOrNull { it.id } ?: 0) + 1
        for (i in mappedCornerBlocks.indices) {
            if (i in supersededCornerIndices) continue
            val corner = mappedCornerBlocks[i]
            val duplicateAlreadyAdded = merged.any { existing ->
                isOverlappingBlock(existing.bounds, corner.bounds) &&
                    compactLower(existing.text) == compactLower(corner.text)
            }
            if (duplicateAlreadyAdded) continue
            merged.add(
                OcrTextBlock(
                    id = nextId++,
                    text = corner.text,
                    bounds = corner.bounds
                )
            )
        }

        return merged
    }

    private fun mappedCornerIndicesOverlapping(
        bounds: OcrRect,
        cornerBlocks: List<OcrTextBlock>
    ): List<Int> {
        val matches = ArrayList<Int>(2)
        for (i in cornerBlocks.indices) {
            if (isOverlappingBlock(bounds, cornerBlocks[i].bounds)) {
                matches.add(i)
            }
        }
        return matches
    }

    private fun isContainedInCrop(bounds: OcrRect, cropBounds: OcrRect): Boolean {
        return bounds.left >= cropBounds.left - CROP_CONTAINMENT_TOLERANCE_PX &&
            bounds.top >= cropBounds.top - CROP_CONTAINMENT_TOLERANCE_PX &&
            bounds.right <= cropBounds.right + CROP_CONTAINMENT_TOLERANCE_PX &&
            bounds.bottom <= cropBounds.bottom + CROP_CONTAINMENT_TOLERANCE_PX
    }

    private fun isOverlappingBlock(a: OcrRect, b: OcrRect): Boolean {
        if (!a.intersects(b)) return false
        val interW = (minOf(a.right, b.right) - maxOf(a.left, b.left)).coerceAtLeast(0)
        val interH = (minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)).coerceAtLeast(0)
        val interArea = interW.toLong() * interH.toLong()
        if (interArea <= 0L) return false
        val areaA = a.width.toLong() * a.height.toLong()
        val areaB = b.width.toLong() * b.height.toLong()
        val minArea = minOf(areaA, areaB).coerceAtLeast(1L)
        val unionArea = (areaA + areaB - interArea).coerceAtLeast(1L)
        val minAreaRatio = interArea.toFloat() / minArea.toFloat()
        val iou = interArea.toFloat() / unionArea.toFloat()
        return minAreaRatio >= OVERLAP_MIN_AREA_RATIO || iou >= OVERLAP_IOU_RATIO
    }

    private fun compactLower(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            if (!ch.isWhitespace()) {
                sb.append(ch.lowercaseChar())
            }
        }
        return sb.toString()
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
