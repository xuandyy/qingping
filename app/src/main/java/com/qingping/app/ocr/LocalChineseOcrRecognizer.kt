package com.qingping.app.ocr

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.qingping.app.engine.ocr.OcrRect
import com.qingping.app.engine.ocr.OcrSkipDecisionEngine
import com.qingping.app.engine.ocr.OcrTextBlock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * On-device OCR recognizer abstraction so decision logic and tests can inject fakes.
 */
interface LocalOcrRecognizer {
    /**
     * Runs OCR on [bitmap].
     *
     * When [recycleBitmapIfCancelled] is true and the coroutine is cancelled before or during
     * native inference, the recognizer takes ownership of [bitmap] and recycles it only after
     * native inference completes, preventing use-after-recycle crashes.
     * On normal return or non-cancellation exception, the caller retains ownership of [bitmap].
     */
    suspend fun recognize(
        bitmap: Bitmap,
        recycleBitmapIfCancelled: Boolean = false,
        splashEngine: OcrSkipDecisionEngine? = null
    ): List<OcrTextBlock>

    fun close()
}

/**
 * Bundled offline ML Kit Chinese text recognizer wrapper.
 *
 * Privacy invariant: performs recognition strictly in memory on the supplied [Bitmap]
 * and never logs or persists recognized text.
 */
class MlKitChineseOcrRecognizer : LocalOcrRecognizer {

    private val lock = Any()

    @Volatile
    private var recognizer: TextRecognizer? = null

    override suspend fun recognize(
        bitmap: Bitmap,
        recycleBitmapIfCancelled: Boolean,
        splashEngine: OcrSkipDecisionEngine?
    ): List<OcrTextBlock> {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return emptyList()
        }

        if (!currentCoroutineContext().isActive) {
            if (recycleBitmapIfCancelled) {
                safeRecycle(bitmap)
            }
            throw CancellationException("OCR cancelled before inference started")
        }

        val client = getOrCreateClient()
        val inputImage = InputImage.fromBitmap(bitmap, 0)
        val mlKitDone = AtomicBoolean(false)
        val deferredRecycle = AtomicBoolean(false)
        val recycled = AtomicBoolean(false)

        fun recycleOnce() {
            if (recycled.compareAndSet(false, true)) {
                safeRecycle(bitmap)
            }
        }

        fun requestDeferredRecycle() {
            if (!recycleBitmapIfCancelled) return
            deferredRecycle.set(true)
            if (mlKitDone.get()) {
                recycleOnce()
            }
        }

        val visionText = try {
            suspendCancellableCoroutine<Text> { continuation ->
                if (recycleBitmapIfCancelled) {
                    continuation.invokeOnCancellation {
                        requestDeferredRecycle()
                    }
                }

                val task = try {
                    client.process(inputImage)
                } catch (error: Throwable) {
                    mlKitDone.set(true)
                    if (deferredRecycle.get()) {
                        recycleOnce()
                    }
                    if (continuation.isActive) {
                        continuation.resumeWithException(error)
                    }
                    return@suspendCancellableCoroutine
                }

                task
                    .addOnSuccessListener { result ->
                        if (continuation.isActive) {
                            continuation.resume(result) { _, _, _ ->
                                requestDeferredRecycle()
                            }
                        }
                    }
                    .addOnFailureListener { error ->
                        if (continuation.isActive) {
                            continuation.resumeWithException(error)
                        }
                    }
                    .addOnCanceledListener {
                        if (continuation.isActive) {
                            continuation.cancel()
                        }
                    }
                    .addOnCompleteListener {
                        mlKitDone.set(true)
                        if (deferredRecycle.get()) {
                            recycleOnce()
                        }
                    }
            }
        } catch (ce: CancellationException) {
            requestDeferredRecycle()
            throw ce
        }

        return extractBlocks(visionText, splashEngine)
    }

    private fun safeRecycle(bitmap: Bitmap) {
        if (!bitmap.isRecycled) {
            try {
                bitmap.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    override fun close() {
        val toClose = synchronized(lock) {
            val current = recognizer
            recognizer = null
            current
        }
        try {
            toClose?.close()
        } catch (_: Throwable) {
        }
    }

    private fun getOrCreateClient(): TextRecognizer {
        recognizer?.let { return it }
        synchronized(lock) {
            recognizer?.let { return it }
            val created = TextRecognition.getClient(
                ChineseTextRecognizerOptions.Builder().build()
            )
            recognizer = created
            return created
        }
    }

    private fun extractBlocks(visionText: Text, splashEngine: OcrSkipDecisionEngine?): List<OcrTextBlock> {
        val blocks = ArrayList<OcrTextBlock>(16)

        for (textBlock in visionText.textBlocks) {
            val lines = textBlock.lines
            if (lines.isNotEmpty()) {
                for (line in lines) {
                    val normalized = line.text.trim()
                    val rect = line.boundingBox
                    if (normalized.isEmpty() || normalized.length > MAX_TEXT_LENGTH || rect == null) {
                        continue
                    }
                    val bounds = OcrRect(rect.left, rect.top, rect.right, rect.bottom)
                    if (!bounds.isValid) continue
                    val whole = OcrTextBlock(blocks.size + 1, normalized, bounds)
                    if (splashEngine != null && splashEngine.mayContainSkip(normalized) && line.elements.size > 1) {
                        val elements = line.elements.mapIndexed { index, element ->
                            val box = element.boundingBox
                            val rect = if (box == null) OcrRect(0, 0, 0, 0)
                                else OcrRect(box.left, box.top, box.right, box.bottom)
                            OcrTextBlock(index, element.text.trim(), rect)
                        }
                        blocks.addAll(splashEngine.groupSplashLine(whole, elements))
                    } else {
                        blocks.add(whole)
                    }
                }
            } else {
                val normalized = textBlock.text.trim()
                val rect = textBlock.boundingBox
                if (normalized.isEmpty() || normalized.length > MAX_TEXT_LENGTH || rect == null) {
                    continue
                }
                val bounds = OcrRect(rect.left, rect.top, rect.right, rect.bottom)
                if (!bounds.isValid) continue
                blocks.add(
                    OcrTextBlock(
                        id = blocks.size + 1,
                        text = normalized,
                        bounds = bounds
                    )
                )
            }
        }

        return blocks
    }

    companion object {
        private const val MAX_TEXT_LENGTH = 60
    }
}
