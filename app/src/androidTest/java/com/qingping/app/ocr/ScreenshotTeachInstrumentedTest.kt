package com.qingping.app.ocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.qingping.app.data.RuleGovernanceStore
import com.qingping.app.engine.ocr.OcrRect
import com.qingping.app.engine.rules.mergeOcrRule
import com.qingping.app.engine.ocr.OcrMatchDecision
import com.qingping.app.engine.ocr.OcrTextBlock
import com.qingping.app.engine.rules.CustomOcrRule
import com.qingping.app.engine.rules.OcrCustomRuleValidator
import com.qingping.app.engine.rules.OcrRegionHint
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class ScreenshotTeachInstrumentedTest {

    @Test fun onlyTheSelectedPhraseUnlocksTheOriginalButtonAfterReload() = runBlocking {
        val pkg = "com.example.demo"
        val bitmap = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        val button = OcrTextBlock(1, "直接进入", OcrRect(820, 110, 1020, 180))
        val copy = OcrTextBlock(2, "本期特别节目由星空旅行计划独家冠名呈现", OcrRect(80, 900, 1000, 975))
        val blocks = listOf(button, copy)
        val existing = CustomOcrRule(pkg, skipKeywords = listOf(button.text), regionHint = OcrRegionHint.TOP_RIGHT)
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val dir = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "teach").toFile()
        try {
            suspend fun trial(rule: CustomOcrRule, input: List<OcrTextBlock> = blocks) =
                ScreenshotTeachAnalyzer.dryRunWithCandidateRule(bitmap, input, pkg, emptyList(), rule).decision
            val missing = OcrMatchDecision.NoAction("missing_ad_evidence")
            assertEquals(missing, trial(existing))
            val selected = copy.text.substringAfter("计划").substringBefore("呈现")
            val merged = mergeOcrRule(existing, CustomOcrRule(pkg, adEvidenceKeywords = listOf(selected)))
            val tap = trial(merged) as OcrMatchDecision.TapTarget
            assertTrue(button.bounds.containsPoint(tap.tapX, tap.tapY))
            assertEquals(missing, trial(merged, listOf(button, copy.copy(text = "免广告" + copy.text))))
            assertTrue(RuleGovernanceStore(dir).saveLocalCustomOcrRules(listOf(merged)))
            val reloaded = RuleGovernanceStore(dir).loadLocalCustomOcrRules().single()
            assertEquals(listOf("独家冠名"), reloaded.adEvidenceKeywords)
            assertEquals(existing.regionHint, reloaded.regionHint)
            assertEquals(tap, trial(reloaded))
        } finally {
            bitmap.recycle()
            dir.deleteRecursively()
        }
    }

    @Test fun realUriBoundsProbeReturnsScaledRenderableImages() = runBlocking {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = java.io.File.createTempFile("teach-fixture", ".png", context.cacheDir)
        try {
            val input = Bitmap.createBitmap(360, 640, Bitmap.Config.ARGB_8888)
            input.eraseColor(Color.CYAN)
            fixture.outputStream().use { check(input.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            input.recycle()
            val uri = android.net.Uri.fromFile(fixture)
            val first = requireNotNull(ScreenshotTeachAnalyzer.decodeScreenshotInMemory(context, uri))
            val second = requireNotNull(ScreenshotTeachAnalyzer.decodeScreenshotInMemory(context, uri, 320))
            assertEquals(320, second.height)
            assertEquals(Color.CYAN, first.getPixel(100, 100))
            val frame = Bitmap.createBitmap(360, 640, Bitmap.Config.ARGB_8888)
            Canvas(frame).drawBitmap(first, 0f, 0f, null)
            assertEquals(Color.CYAN, frame.getPixel(100, 100))
        } finally { fixture.delete() }
        Unit
    }

    @Test
    fun missedSplashAdWithCustomSkipAndEvidenceWorksEndToEndWithRealMlKit() = runBlocking {
        val pillRect = RectF(785f, 126f, 1020f, 198f)
        val bitmap = renderSyntheticScene(
            pillRect = pillRect,
            pillText = "直接进入",
            bottomCueText = "翻一翻探索",
            centerProtectedTexts = emptyList()
        )
        val recognizer = MlKitChineseOcrRecognizer()
        try {
            // 1. Initial diagnosis without custom rule must recognize blocks and return NoAction + plain-Chinese reason
            val analysis = ScreenshotTeachAnalyzer.recognizeAndDiagnose(
                bitmap = bitmap,
                packageName = "com.example.demo",
                existingRules = emptyList(),
                recognizer = recognizer
            )
            assertTrue(
                "Expected ML Kit to recognize custom skip text '直接进入'; blocks=${formatBlocks(analysis.textBlocks)}",
                analysis.textBlocks.any { it.text.replace(" ", "").contains("直接进入") }
            )
            assertTrue(
                "Expected ML Kit to recognize bottom ad cue '翻一翻探索'; blocks=${formatBlocks(analysis.textBlocks)}",
                analysis.textBlocks.any { it.text.replace(" ", "").contains("翻一翻") || it.text.replace(" ", "").contains("探索") }
            )
            assertTrue(
                "Expected initial diagnosis to be NoAction before adding custom rule, got ${analysis.initialDiagnosis}",
                analysis.initialDiagnosis.decision is OcrMatchDecision.NoAction
            )
            assertTrue(
                "Expected non-blank plain-Chinese diagnosis reason",
                analysis.initialDiagnosis.plainReason.isNotBlank()
            )
            assertTrue(
                "Expected non-blank plain-Chinese diagnosis suggestion",
                analysis.initialDiagnosis.suggestion.isNotBlank()
            )

            // 2. Dry-run with candidate custom rule must return TapTarget inside the '直接进入' pill rect
            val candidateRule = CustomOcrRule(
                packageName = "com.example.demo",
                appName = "示例应用",
                skipKeywords = listOf("直接进入"),
                adEvidenceKeywords = listOf("翻一翻探索"),
                regionHint = OcrRegionHint.TOP_RIGHT
            )
            val dryRun = ScreenshotTeachAnalyzer.dryRunWithCandidateRule(
                bitmap = bitmap,
                textBlocks = analysis.textBlocks,
                packageName = "com.example.demo",
                existingRules = emptyList(),
                candidateRule = candidateRule
            )
            assertTrue(
                "Expected TapTarget from dryRunWithCandidateRule, got $dryRun; blocks=${formatBlocks(analysis.textBlocks)}",
                dryRun.decision is OcrMatchDecision.TapTarget
            )
            val tap = dryRun.decision as OcrMatchDecision.TapTarget
            assertTrue(
                "Expected tap (${tap.tapX}, ${tap.tapY}) inside '直接进入' button rect $pillRect",
                pillRect.contains(tap.tapX.toFloat(), tap.tapY.toFloat())
            )
            assertEquals("OCR:自定义跳过", tap.ruleLabel)
        } finally {
            recognizer.close()
            ScreenshotTeachAnalyzer.safeRecycle(bitmap)
        }
    }

    @Test
    fun hardcodedSensitivePageVetoBlocksCustomRuleEvenOnRealOcr() = runBlocking {
        val pillRect = RectF(785f, 126f, 1020f, 198f)
        val bitmap = renderSyntheticScene(
            pillRect = pillRect,
            pillText = "直接进入",
            bottomCueText = "翻一翻探索",
            centerProtectedTexts = listOf("确认支付", "立即支付")
        )
        val recognizer = MlKitChineseOcrRecognizer()
        try {
            val analysis = ScreenshotTeachAnalyzer.recognizeAndDiagnose(
                bitmap = bitmap,
                packageName = "com.example.demo",
                existingRules = emptyList(),
                recognizer = recognizer
            )
            assertTrue(
                "Expected ML Kit to recognize protected payment text; blocks=${formatBlocks(analysis.textBlocks)}",
                analysis.textBlocks.any { it.text.contains("支付") }
            )
            assertTrue(
                "Expected ML Kit to recognize '直接进入' pill; blocks=${formatBlocks(analysis.textBlocks)}",
                analysis.textBlocks.any { it.text.replace(" ", "").contains("直接进入") }
            )

            val candidateRule = CustomOcrRule(
                packageName = "com.example.demo",
                appName = "示例应用",
                skipKeywords = listOf("直接进入"),
                adEvidenceKeywords = listOf("翻一翻探索"),
                regionHint = OcrRegionHint.TOP_RIGHT
            )
            val dryRun = ScreenshotTeachAnalyzer.dryRunWithCandidateRule(
                bitmap = bitmap,
                textBlocks = analysis.textBlocks,
                packageName = "com.example.demo",
                existingRules = emptyList(),
                candidateRule = candidateRule
            )
            assertEquals(
                "Protected payment screen MUST veto custom rule with protected_ui_detected; blocks=${formatBlocks(analysis.textBlocks)}",
                OcrMatchDecision.NoAction("protected_ui_detected"),
                dryRun.decision
            )
        } finally {
            recognizer.close()
            ScreenshotTeachAnalyzer.safeRecycle(bitmap)
        }
    }

    @Test
    fun dangerousSkipWordsAreStrippedByValidatorAndNeverTappedOnRealOcr() = runBlocking {
        // Verify validator directly strips dangerous words
        assertFalse(OcrCustomRuleValidator.validateSkipKeyword("立即获取").valid)
        assertFalse(OcrCustomRuleValidator.validateSkipKeyword("确定").valid)

        val dangerousRuleOnly = CustomOcrRule(
            packageName = "com.example.demo",
            skipKeywords = listOf("立即获取", "确定"),
            adEvidenceKeywords = emptyList(),
            regionHint = OcrRegionHint.TOP_RIGHT
        )
        assertNull(
            "Rule containing only dangerous skip words must sanitize to null",
            OcrCustomRuleValidator.sanitizeRule(dangerousRuleOnly)
        )

        val pillRect = RectF(785f, 126f, 1020f, 198f)
        val bitmap = renderSyntheticScene(
            pillRect = pillRect,
            pillText = "立即获取",
            bottomCueText = "翻一翻探索",
            centerProtectedTexts = listOf("确定")
        )
        val recognizer = MlKitChineseOcrRecognizer()
        try {
            val analysis = ScreenshotTeachAnalyzer.recognizeAndDiagnose(
                bitmap = bitmap,
                packageName = "com.example.demo",
                existingRules = emptyList(),
                recognizer = recognizer
            )
            assertTrue(
                "Expected ML Kit to recognize '立即获取' or '确定'; blocks=${formatBlocks(analysis.textBlocks)}",
                analysis.textBlocks.any { it.text.contains("立即获取") || it.text.contains("确定") }
            )

            // Even if someone passes an unsanitized CustomOcrRule with dangerous skip words + valid ad evidence,
            // runtime/dry-run MUST strip them and NEVER tap!
            val sneakedRule = CustomOcrRule(
                packageName = "com.example.demo",
                skipKeywords = listOf("立即获取", "确定"),
                adEvidenceKeywords = listOf("翻一翻探索"),
                regionHint = OcrRegionHint.TOP_RIGHT
            )
            val dryRun = ScreenshotTeachAnalyzer.dryRunWithCandidateRule(
                bitmap = bitmap,
                textBlocks = analysis.textBlocks,
                packageName = "com.example.demo",
                existingRules = emptyList(),
                candidateRule = sneakedRule
            )
            assertTrue(
                "Dangerous skip words must NEVER produce TapTarget, got $dryRun; blocks=${formatBlocks(analysis.textBlocks)}",
                dryRun.decision is OcrMatchDecision.NoAction
            )
        } finally {
            recognizer.close()
            ScreenshotTeachAnalyzer.safeRecycle(bitmap)
        }
    }

    private fun renderSyntheticScene(
        pillRect: RectF,
        pillText: String,
        bottomCueText: String?,
        centerProtectedTexts: List<String>
    ): Bitmap {
        val width = 1080
        val height = 2400
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        // Clean light gradient splash background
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

        // Top-right dark rounded pill
        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(205, 22, 26, 34)
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(pillRect, pillRect.height() / 2f, pillRect.height() / 2f, pillPaint)

        val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 40f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        drawCenteredText(canvas, pillText, pillRect.centerX(), pillRect.centerY(), pillTextPaint)

        // Optional center protected action buttons
        centerProtectedTexts.forEachIndexed { idx, label ->
            val top = 1120f + idx * 170f
            val btnRect = RectF(220f, top, 860f, top + 120f)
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
            drawCenteredText(canvas, label, btnRect.centerX(), btnRect.centerY(), btnTextPaint)
        }

        // Optional bottom custom ad cue banner
        if (bottomCueText != null) {
            val bannerRect = RectF(100f, 1960f, 980f, 2140f)
            val bannerBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
            }
            canvas.drawRoundRect(bannerRect, 72f, 72f, bannerBg)
            val bannerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(16, 20, 28)
                textSize = 72f
                letterSpacing = 0.06f
                typeface = Typeface.DEFAULT
                textAlign = Paint.Align.CENTER
            }
            drawCenteredText(canvas, bottomCueText, bannerRect.centerX(), bannerRect.centerY(), bannerTextPaint)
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

    private fun formatBlocks(blocks: List<OcrTextBlock>): String {
        if (blocks.isEmpty()) return "[]"
        return blocks.joinToString(separator = "; ", prefix = "[", postfix = "]") { b ->
            String.format(
                Locale.US,
                "#%d\"%s\"@(%d,%d..%d,%d)",
                b.id,
                b.text.replace("\n", " "),
                b.bounds.left,
                b.bounds.top,
                b.bounds.right,
                b.bounds.bottom
            )
        }
    }
}
