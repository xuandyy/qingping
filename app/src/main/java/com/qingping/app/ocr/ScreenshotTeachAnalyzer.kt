package com.qingping.app.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.qingping.app.engine.ocr.ButtonShapeEvidence
import com.qingping.app.engine.ocr.OcrDiagnosis
import com.qingping.app.engine.ocr.OcrScreenContext
import com.qingping.app.engine.ocr.OcrSkipDecisionEngine
import com.qingping.app.engine.ocr.OcrTextBlock
import com.qingping.app.engine.rules.CustomOcrRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

data class ScreenshotTeachAnalysis(
    val imageWidth: Int,
    val imageHeight: Int,
    val textBlocks: List<OcrTextBlock>,
    val initialDiagnosis: OcrDiagnosis,
    val selectableBlocks: List<OcrTextBlock> = textBlocks
)

/**
 * Purely in-memory helper for the "Screenshot Teach" (选图教清屏) workflow.
 *
 * Privacy & resource invariants:
 * - Never writes screenshots, bitmaps, or raw OCR text to disk or persistent logs.
 * - Never invokes accessibility APIs, database writes, or stats counters.
 * - Always recycles intermediate bitmaps immediately and closes owned ML Kit recognizers in `finally`.
 */
object ScreenshotTeachAnalyzer {

    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val LEADING_COUNTDOWN_REGEX = Regex(
        pattern = """^[（(]?(?:1[0-2]|0?[0-9])\s*[sS秒]?[）)]?\s*[|·/:\-—]?\s*""",
        option = RegexOption.IGNORE_CASE
    )
    private val TRAILING_COUNTDOWN_REGEX = Regex(
        pattern = """\s*[|·/:\-—]?\s*[（(]?(?:1[0-2]|0?[0-9])\s*[sS秒]?[）)]?$""",
        option = RegexOption.IGNORE_CASE
    )
    private const val EDGE_SEPARATORS = "|·/:-—()（）[]【】 \t"

    suspend fun decodeScreenshotInMemory(
        context: Context,
        uri: Uri,
        maxDimension: Int = 1440
    ): Bitmap? = withContext(Dispatchers.IO) {
        val safeMaxDim = maxDimension.coerceIn(320, 4096)
        val resolver = context.contentResolver

        val boundsOptions = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        try {
            val stream = resolver.openInputStream(uri) ?: return@withContext null
            // With inJustDecodeBounds Android sets outWidth/outHeight and intentionally returns null.
            stream.use { BitmapFactory.decodeStream(it, null, boundsOptions) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return@withContext null
        }

        val srcWidth = boundsOptions.outWidth
        val srcHeight = boundsOptions.outHeight
        if (srcWidth <= 0 || srcHeight <= 0) {
            return@withContext null
        }

        var sampleSize = 1
        val maxSrcDim = max(srcWidth, srcHeight)
        while (maxSrcDim / (sampleSize * 2) >= safeMaxDim) {
            sampleSize *= 2
        }

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = false
        }

        var decoded: Bitmap? = null
        var scaled: Bitmap? = null
        var argbCopy: Bitmap? = null
        try {
            decoded = resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOptions)
            } ?: return@withContext null

            val currentMax = max(decoded.width, decoded.height)
            val sized = if (currentMax > safeMaxDim) {
                val ratio = safeMaxDim.toFloat() / currentMax.toFloat()
                val targetW = (decoded.width * ratio).roundToInt().coerceAtLeast(1)
                val targetH = (decoded.height * ratio).roundToInt().coerceAtLeast(1)
                scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
                if (scaled !== decoded) {
                    safeRecycle(decoded)
                    decoded = null
                }
                scaled
            } else {
                decoded
            }

            if (sized.config != Bitmap.Config.ARGB_8888) {
                argbCopy = sized.copy(Bitmap.Config.ARGB_8888, false)
                if (argbCopy != null && argbCopy !== sized) {
                    safeRecycle(sized)
                    if (sized === decoded) decoded = null
                    if (sized === scaled) scaled = null
                    return@withContext argbCopy
                }
            }
            sized
        } catch (ce: CancellationException) {
            safeRecycle(argbCopy)
            if (scaled !== decoded) safeRecycle(scaled)
            safeRecycle(decoded)
            throw ce
        } catch (_: Throwable) {
            safeRecycle(argbCopy)
            if (scaled !== decoded) safeRecycle(scaled)
            safeRecycle(decoded)
            null
        }
    }

    suspend fun recognizeAndDiagnose(
        bitmap: Bitmap,
        packageName: String,
        existingRules: List<CustomOcrRule>,
        recognizer: LocalOcrRecognizer? = null
    ): ScreenshotTeachAnalysis = withContext(Dispatchers.Default) {
        val width = if (bitmap.isRecycled) 0 else bitmap.width
        val height = if (bitmap.isRecycled) 0 else bitmap.height
        val decisionEngine = OcrSkipDecisionEngine()

        if (width <= 0 || height <= 0) {
            val emptyContext = OcrScreenContext(
                packageName = packageName,
                activityName = null,
                screenWidth = width,
                screenHeight = height,
                textBlocks = emptyList(),
                customOcrRules = existingRules
            )
            return@withContext ScreenshotTeachAnalysis(
                imageWidth = width,
                imageHeight = height,
                textBlocks = emptyList(),
                initialDiagnosis = decisionEngine.diagnose(emptyContext)
            )
        }

        val ownsRecognizer = recognizer == null
        val activeRecognizer = recognizer ?: MlKitChineseOcrRecognizer()
        val rawBlocks = try {
            TopRightCornerOcrHelper.recognizeWithCornerFallback(
                bitmap = bitmap,
                recognizer = activeRecognizer,
                decisionEngine = decisionEngine,
                recycleBitmapIfCancelled = false
            )
        } finally {
            if (ownsRecognizer) {
                activeRecognizer.close()
            }
        }
        // Keep all observations for safety checks. Only collapse duplicates for display.

        val diagnosis = evaluateInMemory(
            bitmap = bitmap,
            textBlocks = rawBlocks,
            packageName = packageName,
            rules = existingRules,
            decisionEngine = decisionEngine
        )

        ScreenshotTeachAnalysis(
            imageWidth = width,
            imageHeight = height,
            textBlocks = rawBlocks,
            initialDiagnosis = diagnosis,
            selectableBlocks = deduplicateCornerOverlaps(rawBlocks, diagnosis.candidateBlockIds)
        )
    }

    suspend fun dryRunWithCandidateRule(
        bitmap: Bitmap,
        textBlocks: List<OcrTextBlock>,
        packageName: String,
        existingRules: List<CustomOcrRule>,
        candidateRule: CustomOcrRule?
    ): OcrDiagnosis = withContext(Dispatchers.Default) {
        val mergedRules = if (candidateRule != null) {
            listOf(candidateRule) + existingRules
        } else {
            existingRules
        }
        evaluateInMemory(
            bitmap = bitmap,
            textBlocks = textBlocks,
            packageName = packageName,
            rules = mergedRules,
            decisionEngine = OcrSkipDecisionEngine()
        )
    }

    /**
     * Strips leading/trailing countdown tokens (e.g. "直接进入 3s" -> "直接进入") so custom skip
     * keywords saved from a screenshot match across every countdown second at runtime.
     */
    fun extractCleanSkipKeyword(rawText: String): String {
        val collapsed = WHITESPACE_REGEX.replace(rawText.trim(), " ")
        if (collapsed.isEmpty()) return ""
        var text = collapsed.trim { it in EDGE_SEPARATORS }
        val leadMatch = LEADING_COUNTDOWN_REGEX.find(text)
        if (leadMatch != null && leadMatch.value.length < text.length) {
            text = text.substring(leadMatch.value.length)
        }
        val trailMatch = TRAILING_COUNTDOWN_REGEX.find(text)
        if (trailMatch != null && trailMatch.value.length < text.length) {
            text = text.substring(0, text.length - trailMatch.value.length)
        }
        text = text.trim { it in EDGE_SEPARATORS }
        return if (text.any { it.isLetter() }) text else collapsed
    }

    fun safeRecycle(bitmap: Bitmap?) {
        if (bitmap != null && !bitmap.isRecycled) {
            try {
                bitmap.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    private fun deduplicateCornerOverlaps(
        blocks: List<OcrTextBlock>, candidateIds: Set<Int>
    ): List<OcrTextBlock> {
        if (blocks.size <= 1) return blocks
        val kept = ArrayList<OcrTextBlock>(blocks.size)
        for (block in blocks) {
            val compact = WHITESPACE_REGEX.replace(block.text.trim(), "").lowercase()
            if (compact.isEmpty() || !block.bounds.isValid) continue
            val duplicate = kept.indexOfFirst { existing ->
                val existingCompact = WHITESPACE_REGEX.replace(existing.text.trim(), "").lowercase()
                existingCompact == compact && stronglyOverlaps(existing.bounds, block.bounds)
            }
            if (duplicate < 0) {
                kept.add(block)
            } else if (block.id in candidateIds) {
                val old = kept[duplicate].bounds
                if (block.bounds.width * block.bounds.height < old.width * old.height ||
                    kept[duplicate].id !in candidateIds
                ) kept[duplicate] = block
            }
        }
        return kept
    }

    private fun stronglyOverlaps(a: com.qingping.app.engine.ocr.OcrRect, b: com.qingping.app.engine.ocr.OcrRect): Boolean {
        if (!a.intersects(b)) return false
        val interLeft = max(a.left, b.left)
        val interTop = max(a.top, b.top)
        val interRight = kotlin.math.min(a.right, b.right)
        val interBottom = kotlin.math.min(a.bottom, b.bottom)
        val interArea = (interRight - interLeft).coerceAtLeast(0).toLong() *
            (interBottom - interTop).coerceAtLeast(0).toLong()
        if (interArea <= 0L) return false
        val areaA = a.width.toLong() * a.height.toLong()
        val areaB = b.width.toLong() * b.height.toLong()
        val minArea = kotlin.math.min(areaA, areaB).coerceAtLeast(1L)
        return interArea.toFloat() / minArea.toFloat() >= 0.5f
    }

    private fun evaluateInMemory(
        bitmap: Bitmap,
        textBlocks: List<OcrTextBlock>,
        packageName: String,
        rules: List<CustomOcrRule>,
        decisionEngine: OcrSkipDecisionEngine
    ): OcrDiagnosis {
        val width = if (bitmap.isRecycled) 0 else bitmap.width
        val height = if (bitmap.isRecycled) 0 else bitmap.height

        val candidates = if (width > 0 && height > 0 && textBlocks.isNotEmpty()) {
            decisionEngine.findSkipCandidates(
                textBlocks = textBlocks,
                screenWidth = width,
                screenHeight = height,
                customOcrRules = rules,
                packageName = packageName
            )
        } else {
            emptyList()
        }

        val shapeMap = LinkedHashMap<Int, ButtonShapeEvidence>(candidates.size)
        if (!bitmap.isRecycled) {
            for (candidate in candidates) {
                shapeMap[candidate.id] = PixelButtonShapeAnalyzer.analyzeCandidate(bitmap, candidate.bounds)
            }
        }

        val context = OcrScreenContext(
            packageName = packageName,
            activityName = null,
            screenWidth = width,
            screenHeight = height,
            textBlocks = textBlocks,
            shapeByBlockId = shapeMap,
            hasAccessibilityAdEvidence = false,
            isAdActivity = false,
            hasProtectedAccessibilityNode = false,
            isMiniProgramHost = false,
            customOcrRules = rules
        )
        return decisionEngine.diagnose(context)
    }
}
