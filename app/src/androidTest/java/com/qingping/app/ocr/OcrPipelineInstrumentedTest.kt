package com.qingping.app.ocr

import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qingping.app.engine.ocr.ButtonShapeEvidence
import com.qingping.app.engine.ocr.OcrMatchDecision
import com.qingping.app.engine.ocr.OcrScreenContext
import com.qingping.app.engine.ocr.OcrSkipDecisionEngine
import com.qingping.app.engine.ocr.OcrTextBlock
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class OcrPipelineInstrumentedTest {

    @Test
    fun offlineMlKitRecognizesSelfDrawnSplashAdAndRejectsNonAd() = runBlocking {
        val recognizer = MlKitChineseOcrRecognizer()
        val engine = OcrSkipDecisionEngine()
        val pillRect = RectF(815f, 126f, 1005f, 194f)

        try {
            // 1. Positive scene: light gradient bg, top-right dark translucent pill "跳过 3s",
            //    top-left "互动广告", bottom banner "摇一摇跳转详情页".
            val positiveBitmap = renderSyntheticScene(
                pillRect = pillRect,
                pillText = "跳过 3s",
                topLeftText = "互动广告",
                centerText = null,
                bottomBannerText = "摇一摇跳转详情页",
                actionButtonText = null
            )
            try {
                val (blocks, shapeMap, decision) = runPipeline(
                    recognizer = recognizer,
                    engine = engine,
                    bitmap = positiveBitmap,
                    packageName = "com.example.synthetic.splash"
                )
                assertTrue(
                    "Expected TapTarget for positive synthetic splash ad, got $decision; " +
                        "blocks=${formatBlocks(blocks, positiveBitmap.width, positiveBitmap.height)}; " +
                        "shapes=$shapeMap",
                    decision is OcrMatchDecision.TapTarget
                )
                decision as OcrMatchDecision.TapTarget
                assertTrue(
                    "Expected tap (${decision.tapX}, ${decision.tapY}) inside top-right pill $pillRect",
                    pillRect.contains(decision.tapX.toFloat(), decision.tapY.toFloat())
                )
            } finally {
                if (!positiveBitmap.isRecycled) positiveBitmap.recycle()
            }

            // 2. Negative scene 1: same pill "跳过" at top-right with "欢迎使用新手引导" and NO ad evidence.
            val onboardingBitmap = renderSyntheticScene(
                pillRect = pillRect,
                pillText = "跳过",
                topLeftText = null,
                centerText = "欢迎使用新手引导",
                bottomBannerText = null,
                actionButtonText = null
            )
            try {
                val (blocks, shapeMap, decision) = runPipeline(
                    recognizer = recognizer,
                    engine = engine,
                    bitmap = onboardingBitmap,
                    packageName = "com.example.synthetic.onboarding"
                )
                assertTrue(
                    "Expected OCR to read synthetic onboarding text before asserting NoAction; " +
                        "blocks=${formatBlocks(blocks, onboardingBitmap.width, onboardingBitmap.height)}",
                    blocks.any { it.text.contains("跳过") || it.text.contains("引导") }
                )
                assertTrue(
                    "Expected NoAction for onboarding screen without ad evidence, got $decision; " +
                        "blocks=${formatBlocks(blocks, onboardingBitmap.width, onboardingBitmap.height)}; " +
                        "shapes=$shapeMap",
                    decision is OcrMatchDecision.NoAction
                )
            } finally {
                if (!onboardingBitmap.isRecycled) onboardingBitmap.recycle()
            }

            // 3. Negative scene 2: top-right pill "跳过 3s" + "广告" + "确认支付" button.
            val paymentBitmap = renderSyntheticScene(
                pillRect = pillRect,
                pillText = "跳过 3s",
                topLeftText = "广告",
                centerText = null,
                bottomBannerText = null,
                actionButtonText = "确认支付"
            )
            try {
                val (blocks, shapeMap, decision) = runPipeline(
                    recognizer = recognizer,
                    engine = engine,
                    bitmap = paymentBitmap,
                    packageName = "com.example.synthetic.payment"
                )
                assertTrue(
                    "Expected OCR to read both skip pill and protected payment text; " +
                        "blocks=${formatBlocks(blocks, paymentBitmap.width, paymentBitmap.height)}",
                    blocks.any { it.text.contains("跳过") } && blocks.any { it.text.contains("支付") }
                )
                assertTrue(
                    "Expected NoAction when protected '确认支付' button is visible, got $decision; " +
                        "blocks=${formatBlocks(blocks, paymentBitmap.width, paymentBitmap.height)}; " +
                        "shapes=$shapeMap",
                    decision is OcrMatchDecision.NoAction
                )
            } finally {
                if (!paymentBitmap.isRecycled) paymentBitmap.recycle()
            }

            // 4. Negative scene 3: normal app page with a small solid red unread badge "2"
            //    at top-right (36x36px) and bottom tabs ("首页", "消息", "我的").
            val unreadBadgeBitmap = renderUnreadBadgeAppScene()
            try {
                val (blocks, shapeMap, decision) = runPipeline(
                    recognizer = recognizer,
                    engine = engine,
                    bitmap = unreadBadgeBitmap,
                    packageName = "com.example.synthetic.inbox"
                )
                assertTrue(
                    "Expected OCR to read normal app navigation text before asserting NoAction; " +
                        "blocks=${formatBlocks(blocks, unreadBadgeBitmap.width, unreadBadgeBitmap.height)}",
                    blocks.any { it.text.contains("首页") || it.text.contains("消息") || it.text.contains("我的") }
                )
                assertTrue(
                    "Expected NoAction for normal app page with top-right red unread badge '2', got $decision; " +
                        "blocks=${formatBlocks(blocks, unreadBadgeBitmap.width, unreadBadgeBitmap.height)}; " +
                        "shapes=$shapeMap",
                    decision is OcrMatchDecision.NoAction
                )
            } finally {
                if (!unreadBadgeBitmap.isRecycled) unreadBadgeBitmap.recycle()
            }
        } finally {
            recognizer.close()
        }
    }

    @Test
    fun evaluateOptionalExternalSamplesIfProvided() = runBlocking {
        val sampleDirPath = InstrumentationRegistry.getArguments().getString("ocrSampleDir")
        if (sampleDirPath.isNullOrBlank()) {
            Log.i(TAG, "Optional OCR sample evaluation skipped: ocrSampleDir not provided")
            return@runBlocking
        }

        val sampleDir = File(sampleDirPath)
        val files = sampleDir.listFiles { file ->
            file.isFile && (
                file.name.endsWith(".jpg", ignoreCase = true) ||
                    file.name.endsWith(".png", ignoreCase = true)
                )
        }?.sortedBy { it.name } ?: emptyList()

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (files.isEmpty()) {
            val emptyMsg = "OcrSampleEval: no .jpg/.png files found in $sampleDirPath"
            Log.i(TAG, emptyMsg)
            println(emptyMsg)
            sendStatusLine(instrumentation, emptyMsg)
            return@runBlocking
        }

        val recognizer = MlKitChineseOcrRecognizer()
        val engine = OcrSkipDecisionEngine()
        val decodeOptions = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }

        try {
            for (file in files) {
                val bitmap = BitmapFactory.decodeFile(file.absolutePath, decodeOptions)
                if (bitmap == null) {
                    val err = "SAMPLE=${file.name} | ERROR=decode_failed"
                    Log.i(TAG, err)
                    println(err)
                    sendStatusLine(instrumentation, err)
                    continue
                }

                try {
                    val startMs = SystemClock.elapsedRealtime()
                    val blocks = TopRightCornerOcrHelper.recognizeWithCornerFallback(
                        bitmap = bitmap,
                        recognizer = recognizer,
                        decisionEngine = engine
                    )
                    val latencyMs = SystemClock.elapsedRealtime() - startMs

                    val candidates = engine.findSkipCandidates(blocks, bitmap.width, bitmap.height)
                    val shapeByBlockId = buildMap(candidates.size) {
                        for (candidate in candidates) {
                            put(
                                candidate.id,
                                PixelButtonShapeAnalyzer.analyzeCandidate(bitmap, candidate.bounds)
                            )
                        }
                    }

                    val decision = engine.evaluate(
                        OcrScreenContext(
                            packageName = "com.qingping.sample.eval",
                            activityName = null,
                            screenWidth = bitmap.width,
                            screenHeight = bitmap.height,
                            textBlocks = blocks,
                            shapeByBlockId = shapeByBlockId
                        )
                    )

                    val summary = buildString {
                        append("SAMPLE=").append(file.name)
                        append(" | SIZE=").append(bitmap.width).append('x').append(bitmap.height)
                        append(" | OCR_MS=").append(latencyMs)
                        append("\n  OCR_LINES(").append(blocks.size).append(")=")
                            .append(formatBlocks(blocks, bitmap.width, bitmap.height))
                        append("\n  CANDIDATES(").append(candidates.size).append(")=")
                        if (candidates.isEmpty()) {
                            append("[]")
                        } else {
                            append(
                                candidates.joinToString(separator = "; ", prefix = "[", postfix = "]") { c ->
                                    val shape = shapeByBlockId[c.id]
                                    val shapeStr = if (shape == null) {
                                        "null"
                                    } else {
                                        String.format(
                                            Locale.US,
                                            "shape=%s,distinct=%b,contrast=%.2f,uniformity=%.2f,edge=%.2f,ring=%b,strong=%b,box=%s",
                                            shape.shapeKind,
                                            shape.hasDistinctContainer,
                                            shape.contrastRatio,
                                            shape.interiorUniformity,
                                            shape.edgeContinuity,
                                            shape.hasProgressRing,
                                            shape.isStrongButtonShape,
                                            shape.containerBounds?.let { "[${it.left},${it.top},${it.right},${it.bottom}]" } ?: "null"
                                        )
                                    }
                                    "id=${c.id},kind=${c.kind},text=\"${c.normalizedText}\"," +
                                        "bounds=[${c.bounds.left},${c.bounds.top},${c.bounds.right},${c.bounds.bottom}],$shapeStr"
                                }
                            )
                        }
                        append("\n  DECISION=")
                        when (decision) {
                            is OcrMatchDecision.TapTarget -> {
                                val normX = decision.tapX.toFloat() / bitmap.width.coerceAtLeast(1)
                                val normY = decision.tapY.toFloat() / bitmap.height.coerceAtLeast(1)
                                append("TapTarget(x=").append(decision.tapX)
                                    .append(",y=").append(decision.tapY)
                                    .append(String.format(Locale.US, ",norm=(%.3f,%.3f)", normX, normY))
                                    .append(",blockId=").append(decision.matchedBlockId)
                                    .append(",ruleLabel=").append(decision.ruleLabel)
                                    .append(",evidenceTags=").append(decision.evidenceTags.sorted())
                                    .append(')')
                            }

                            is OcrMatchDecision.NoAction -> {
                                append("NoAction(reason=").append(decision.reason).append(')')
                            }
                        }
                    }

                    Log.i(TAG, summary)
                    println(summary)
                    sendStatusLine(instrumentation, summary)
                } finally {
                    if (!bitmap.isRecycled) {
                        bitmap.recycle()
                    }
                }
            }
        } finally {
            recognizer.close()
        }
    }

    private data class PipelineOutcome(
        val blocks: List<OcrTextBlock>,
        val shapeByBlockId: Map<Int, ButtonShapeEvidence>,
        val decision: OcrMatchDecision
    )

    private suspend fun runPipeline(
        recognizer: MlKitChineseOcrRecognizer,
        engine: OcrSkipDecisionEngine,
        bitmap: Bitmap,
        packageName: String
    ): PipelineOutcome {
        val blocks = TopRightCornerOcrHelper.recognizeWithCornerFallback(
            bitmap = bitmap,
            recognizer = recognizer,
            decisionEngine = engine
        )
        val candidates = engine.findSkipCandidates(blocks, bitmap.width, bitmap.height)
        val shapeByBlockId = buildMap(candidates.size) {
            for (candidate in candidates) {
                put(
                    candidate.id,
                    PixelButtonShapeAnalyzer.analyzeCandidate(bitmap, candidate.bounds)
                )
            }
        }
        val decision = engine.evaluate(
            OcrScreenContext(
                packageName = packageName,
                activityName = null,
                screenWidth = bitmap.width,
                screenHeight = bitmap.height,
                textBlocks = blocks,
                shapeByBlockId = shapeByBlockId
            )
        )
        return PipelineOutcome(blocks, shapeByBlockId, decision)
    }

    private fun renderUnreadBadgeAppScene(): Bitmap {
        val width = 1080
        val height = 2400
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        // Clean light app background
        canvas.drawColor(Color.rgb(248, 249, 251))

        // Top app bar
        val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        canvas.drawRect(0f, 0f, width.toFloat(), 230f, barPaint)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(30, 34, 42)
            textSize = 48f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.LEFT
        }
        canvas.drawText("消息中心", 56f, 175f, titlePaint)

        // Small solid red unread badge "2" at top-right (36x36px)
        val badgeRect = RectF(970f, 140f, 1006f, 176f)
        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(235, 58, 58)
            style = Paint.Style.FILL
        }
        canvas.drawOval(badgeRect, badgePaint)

        val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        drawCenteredText(canvas, "2", badgeRect.centerX(), badgeRect.centerY(), badgeTextPaint)

        // Bottom navigation bar with tabs ("首页", "消息", "我的")
        canvas.drawRect(0f, 2220f, width.toFloat(), height.toFloat(), barPaint)
        val dividerPaint = Paint().apply {
            color = Color.rgb(230, 232, 236)
            strokeWidth = 2f
        }
        canvas.drawLine(0f, 2220f, width.toFloat(), 2220f, dividerPaint)

        val tabPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(68, 74, 86)
            textSize = 36f
            typeface = Typeface.DEFAULT
            textAlign = Paint.Align.CENTER
        }
        drawCenteredText(canvas, "首页", width * 0.2f, 2310f, tabPaint)
        drawCenteredText(canvas, "消息", width * 0.5f, 2310f, tabPaint)
        drawCenteredText(canvas, "我的", width * 0.8f, 2310f, tabPaint)

        return bitmap
    }

    private fun renderSyntheticScene(
        pillRect: RectF,
        pillText: String,
        topLeftText: String?,
        centerText: String?,
        bottomBannerText: String?,
        actionButtonText: String?
    ): Bitmap {
        val width = 1080
        val height = 2400
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        // Light gradient background
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f,
                0f,
                0f,
                height.toFloat(),
                Color.rgb(245, 248, 255),
                Color.rgb(225, 234, 248),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        // Top-right dark translucent rounded pill
        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(195, 22, 26, 34)
            style = Paint.Style.FILL
        }
        val pillRadius = pillRect.height() / 2f
        canvas.drawRoundRect(pillRect, pillRadius, pillRadius, pillPaint)

        val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 40f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        drawCenteredText(canvas, pillText, pillRect.centerX(), pillRect.centerY(), pillTextPaint)

        // Optional top-left badge
        if (topLeftText != null) {
            val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(60, 68, 82)
                textSize = 34f
                typeface = Typeface.DEFAULT
                textAlign = Paint.Align.LEFT
            }
            canvas.drawText(topLeftText, 64f, 174f, badgePaint)
        }

        // Optional center headline
        if (centerText != null) {
            val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(28, 34, 46)
                textSize = 58f
                typeface = Typeface.DEFAULT_BOLD
                textAlign = Paint.Align.CENTER
            }
            canvas.drawText(centerText, width / 2f, height * 0.48f, centerPaint)
        }

        // Optional bottom banner
        if (bottomBannerText != null) {
            val bannerRect = RectF(140f, 2000f, 940f, 2120f)
            val bannerBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(220, 255, 255, 255)
            }
            canvas.drawRoundRect(bannerRect, 60f, 60f, bannerBg)
            val bannerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(30, 36, 48)
                textSize = 42f
                typeface = Typeface.DEFAULT_BOLD
                textAlign = Paint.Align.CENTER
            }
            drawCenteredText(canvas, bottomBannerText, bannerRect.centerX(), bannerRect.centerY(), bannerTextPaint)
        }

        // Optional protected action button
        if (actionButtonText != null) {
            val btnRect = RectF(220f, 1880f, 860f, 2010f)
            val btnBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(22, 119, 255)
            }
            canvas.drawRoundRect(btnRect, 24f, 24f, btnBg)
            val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 46f
                typeface = Typeface.DEFAULT_BOLD
                textAlign = Paint.Align.CENTER
            }
            drawCenteredText(canvas, actionButtonText, btnRect.centerX(), btnRect.centerY(), btnTextPaint)
        }

        return bitmap
    }

    private fun drawCenteredText(
        canvas: Canvas,
        text: String,
        cx: Float,
        cy: Float,
        paint: Paint
    ) {
        val fm = paint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) / 2f
        canvas.drawText(text, cx, baseline, paint)
    }

    private fun formatBlocks(blocks: List<OcrTextBlock>, width: Int, height: Int): String {
        if (blocks.isEmpty()) return "[]"
        val w = width.coerceAtLeast(1).toFloat()
        val h = height.coerceAtLeast(1).toFloat()
        return blocks.joinToString(separator = "; ", prefix = "[", postfix = "]") { b ->
            String.format(
                Locale.US,
                "#%d\"%s\"@(%.2f,%.2f..%.2f,%.2f)",
                b.id,
                b.text.replace("\n", " "),
                b.bounds.left / w,
                b.bounds.top / h,
                b.bounds.right / w,
                b.bounds.bottom / h
            )
        }
    }

    private fun sendStatusLine(instrumentation: Instrumentation, text: String) {
        val bundle = Bundle().apply {
            putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\n$text\n")
        }
        instrumentation.sendStatus(0, bundle)
    }

    companion object {
        private const val TAG = "OcrSampleEval"
    }
}
