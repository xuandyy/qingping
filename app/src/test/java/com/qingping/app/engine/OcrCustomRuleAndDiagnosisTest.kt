package com.qingping.app.engine

import com.qingping.app.data.RuleGovernanceStore
import com.qingping.app.engine.ocr.ButtonShapeEvidence
import com.qingping.app.engine.ocr.ButtonShapeKind
import com.qingping.app.engine.ocr.CandidateKind
import com.qingping.app.engine.ocr.OcrMatchDecision
import com.qingping.app.engine.ocr.OcrRect
import com.qingping.app.engine.ocr.OcrScreenContext
import com.qingping.app.engine.ocr.OcrSkipDecisionEngine
import com.qingping.app.engine.ocr.OcrTextBlock
import com.qingping.app.engine.rules.CustomOcrRule
import com.qingping.app.engine.rules.CustomOcrRuleOrigin
import com.qingping.app.engine.rules.ExternalRuleJsonCodec
import com.qingping.app.engine.rules.ExternalRuleParserAndValidator
import com.qingping.app.engine.rules.OcrCustomRuleValidator
import com.qingping.app.engine.rules.OcrRegionHint
import com.qingping.app.engine.rules.RuleMerger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import com.qingping.app.model.RuleSource
import com.qingping.app.engine.rules.mergeOcrRule
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.nio.file.Files

class OcrCustomRuleAndDiagnosisTest {

    private val engine = OcrSkipDecisionEngine()
    private val baseConfig = SkipRuleConfig(
        globalSkipKeywords = listOf("跳过", "跳过广告"),
        excludedSkipPhrases = listOf("跳过登录", "跳过此步骤", "跳过引导"),
        jumpDialogHints = emptyList(),
        jumpDialogSafeTargetHints = emptyList(),
        jumpDialogCancelLabels = emptyList(),
        defaultSafeBridgePackages = emptySet(),
        appRulesByPackage = emptyMap()
    )

    @Test fun mergeKeepsRegionsAndNeverSilentlyDropsWords() {
        val top = CustomOcrRule("com.example.test", skipKeywords = listOf("直接进入"), regionHint = OcrRegionHint.TOP_RIGHT)
        val bottom = top.copy(regionHint = OcrRegionHint.BOTTOM_RIGHT)
        assertThrows(IllegalArgumentException::class.java) { mergeOcrRule(top, bottom) }
        assertThrows(IllegalArgumentException::class.java) { mergeOcrRule(top, top.copy(regionHint = OcrRegionHint.ANY_TOP)) }
        assertEquals(top, mergeOcrRule(top, top))
        val evidence = bottom.copy(skipKeywords = emptyList(), adEvidenceKeywords = listOf("品牌赞助"))
        assertEquals(top.regionHint, mergeOcrRule(top, evidence).regionHint)
        assertEquals(top.regionHint, mergeOcrRule(evidence, top).regionHint)
        assertThrows(IllegalArgumentException::class.java) {
            mergeOcrRule(top, top.copy(skipKeywords = (1..10).map { "跳过项$it" }))
        }
    }

    @Test fun selectedEvidenceCannotComeFromTheButtonOrItsOverlappingOcrCopy() {
        val pkg = "com.example.custom"
        val rule = CustomOcrRule(pkg, skipKeywords = listOf("直接进入"), adEvidenceKeywords = listOf("直接"))
        val button = OcrTextBlock(1, "直接进入", OcrRect(820, 110, 1020, 180))
        val partial = OcrTextBlock(2, "直接", OcrRect(820, 110, 920, 180))
        for (blocks in listOf(listOf(button), listOf(button, partial))) {
            val screen = OcrScreenContext(pkg, null, 1080, 2400, blocks, customOcrRules = listOf(rule))
            val diagnosis = engine.diagnose(screen)
            assertEquals(OcrMatchDecision.NoAction("missing_ad_evidence"), diagnosis.decision)
            assertFalse(diagnosis.hasAdEvidence)
        }
        for (word in listOf("独", "名".repeat(17), "跳过", "登录")) {
            assertFalse(OcrCustomRuleValidator.validateAdEvidenceKeyword(word).valid)
        }
    }

    @Test fun customPhrasesCannotTurnAnOnboardingButtonOrMergedLineIntoATarget() {
        val pkg = "com.example.custom"
        val rule = CustomOcrRule(pkg, skipKeywords = listOf("互动广告 跳过"), adEvidenceKeywords = listOf("独家冠名"))
        val button = OcrTextBlock(1, "跳过", OcrRect(860, 110, 990, 180))
        val line = OcrTextBlock(2, "今日节目由星空独家冠名呈现", OcrRect(100, 800, 920, 875))
        val shape = ButtonShapeEvidence(ButtonShapeKind.PILL, true, 2f, 0.8f, 0.8f)
        val screen = OcrScreenContext(pkg, null, 1080, 2400, listOf(button, line),
            shapeByBlockId = mapOf(1 to shape), customOcrRules = listOf(rule))
        assertTrue(engine.evaluate(screen) is OcrMatchDecision.TapTarget)
        val merged = button.copy(text = "互动广告 跳过", bounds = OcrRect(720, 110, 990, 180))
        assertTrue(engine.evaluate(screen.copy(textBlocks = listOf(merged, line))) is OcrMatchDecision.NoAction)
        for (guard in listOf("新手引导", "用户协议", "确认支付", "账号登录")) {
            val guarded = screen.copy(textBlocks = screen.textBlocks + OcrTextBlock(3, guard, OcrRect(280, 330, 750, 410)))
            assertTrue(guard, engine.evaluate(guarded) is OcrMatchDecision.NoAction)
        }
    }

    @Test fun emptyOrLossyExportIsRefused() {
        assertThrows(IllegalArgumentException::class.java) {
            ExternalRuleJsonCodec.exportV2PackJson("test", "1", emptyList(), emptyList())
        }
        val unsafe = CustomOcrRule("com.example.test", skipKeywords = listOf("直接进入", "支付"))
        assertThrows(IllegalArgumentException::class.java) {
            ExternalRuleJsonCodec.exportV2PackJson("test", "1", emptyList(), listOf(unsafe))
        }
    }

    @Test fun provenanceReflectsTheMatchingRuleAndEvidenceNotInstalledRules() {
        val custom = CustomOcrRule("com.example.custom", skipKeywords = listOf("直接进入"), regionHint = OcrRegionHint.BOTTOM_RIGHT)
        val evidence = custom.copy(skipKeywords = emptyList(), adEvidenceKeywords = listOf("独家冠名"))
        val unrelated = evidence.copy(adEvidenceKeywords = listOf("星空之旅"), origin = CustomOcrRuleOrigin.EXTERNAL)
        fun source(vararg rules: CustomOcrRule): RuleSource {
            val ctx = OcrScreenContext("com.example.custom", null, 1080, 2400, listOf(
                OcrTextBlock(1, "3s 直接进入", OcrRect(820, 2060, 1020, 2140)),
                OcrTextBlock(2, "独家冠名呈现", OcrRect(120, 1980, 420, 2040))
            ), customOcrRules = rules.toList())
            return (engine.evaluate(ctx) as OcrMatchDecision.TapTarget).ruleSource
        }
        assertEquals(RuleSource.LOCAL, source(custom, evidence, unrelated))
        assertEquals(RuleSource.EXTERNAL, source(custom.copy(origin = CustomOcrRuleOrigin.EXTERNAL),
            evidence.copy(origin = CustomOcrRuleOrigin.EXTERNAL)))
        assertEquals(RuleSource.LOCAL_EXTERNAL, source(custom, evidence.copy(origin = CustomOcrRuleOrigin.EXTERNAL)))
        for (value in RuleSource.entries) assertEquals(value, RuleSource.fromStorage(value.name))
    }

    @Test
    fun validatorEnforcesHardcodedGuardrails() {
        // Protected packages banned
        assertFalse(OcrCustomRuleValidator.validatePackageName("com.tencent.mm").valid)
        assertFalse(OcrCustomRuleValidator.validatePackageName("com.eg.android.AlipayGphone").valid)
        assertFalse(OcrCustomRuleValidator.validatePackageName("com.icbc.bank.mobile").valid)
        assertFalse(OcrCustomRuleValidator.validatePackageName("com.android.settings").valid)
        assertFalse(OcrCustomRuleValidator.validatePackageName("com.qingping.app").valid)
        assertTrue(OcrCustomRuleValidator.validatePackageName(null).valid)
        assertTrue(OcrCustomRuleValidator.validatePackageName("com.example.reader").valid)

        // Dangerous / generic skip words banned
        for (bad in listOf(
            "关闭", "确定", "同意", "取消", "返回", "允许", "打开", "完成", "继续", "下一步",
            "删除", "卸载", "进入", "首页", "开通VIP", "立即获取", "免费领取", "跳过登录",
            "去看看", "查看详情", "123", "!!!", "跳", "跳过这个超过十二个字的开屏"
        )) {
            assertFalse("Expected '$bad' to be rejected", OcrCustomRuleValidator.validateSkipKeyword(bad).valid)
        }

        // Safe custom skip words accepted
        for (good in listOf("直接进入", "进入首页", "关闭开屏", "关闭广告", "跳过广告", "跳过推广")) {
            assertTrue("Expected '$good' to be valid", OcrCustomRuleValidator.validateSkipKeyword(good).valid)
        }

        // Generic ad evidence words banned, specific ones accepted
        for (badEv in listOf("首页", "我的", "消息", "跳过", "关闭", "确定", "1234")) {
            assertFalse("Expected '$badEv' to be rejected", OcrCustomRuleValidator.validateAdEvidenceKeyword(badEv).valid)
        }
        assertTrue(OcrCustomRuleValidator.validateAdEvidenceKeyword("品牌赞助").valid)
        assertTrue(OcrCustomRuleValidator.validateAdEvidenceKeyword("独家冠名").valid)
    }

    @Test
    fun v2PackSupportsOcrOnlyRulesRejectsCoordinatesAndExportsCleanly() {
        val ocrOnlyJson = """
            {
              "schemaVersion": 2,
              "bundleName": "OCR 自定义包",
              "bundleVersion": "2.0",
              "ocrRules": [
                {
                  "packageName": "com.example.reader",
                  "appName": "示例阅读",
                  "skipKeywords": ["直接进入", "确定"],
                  "adEvidenceKeywords": ["品牌赞助", "首页"],
                  "regionHint": "bottom_right"
                },
                {
                  "packageName": "com.example.coords",
                  "skipKeywords": ["关闭开屏"],
                  "tapX": 900,
                  "tapY": 120
                },
                {
                  "packageName": "com.tencent.mm",
                  "skipKeywords": ["直接进入"]
                }
              ]
            }
        """.trimIndent()

        val preview = ExternalRuleParserAndValidator.parseAndValidate(ocrOnlyJson, baseConfig, nowMs = 1234L)
        assertNull(preview.fatalError)
        assertEquals(0, preview.acceptedCount)
        assertEquals(1, preview.acceptedOcrCount)
        assertEquals(1, preview.totalAcceptedCount)
        assertEquals(2, preview.rejectedEntries.size)
        val bundle = requireNotNull(preview.candidateBundle)
        assertEquals(1, bundle.ocrRules.size)
        val rule = bundle.ocrRules.first()
        assertEquals("com.example.reader", rule.packageName)
        assertEquals(listOf("直接进入"), rule.skipKeywords)
        assertEquals(listOf("品牌赞助"), rule.adEvidenceKeywords)
        assertEquals(OcrRegionHint.BOTTOM_RIGHT, rule.regionHint)
        assertEquals(CustomOcrRuleOrigin.EXTERNAL, rule.origin)

        // Storage round-trip preserves ocrRules
        val reloaded = ExternalRuleJsonCodec.fromStorageJson(ExternalRuleJsonCodec.toJson(bundle), baseConfig)
        assertEquals(bundle, reloaded)

        // Export v2 JSON has no coordinates and re-imports cleanly
        val exported = ExternalRuleJsonCodec.exportV2PackJson(
            bundleName = "导出测试包",
            bundleVersion = "1.0",
            nodeRules = emptyList(),
            ocrRules = bundle.ocrRules
        )
        assertFalse(exported.contains("tapPoint"))
        assertFalse(exported.contains("tapX"))
        assertFalse(exported.contains("bounds"))
        val reimported = ExternalRuleParserAndValidator.parseAndValidate(exported, baseConfig)
        assertNull(reimported.fatalError)
        assertEquals(1, reimported.acceptedOcrCount)
    }

    @Test
    fun localCustomOcrStorePersistsAndRevalidatesOnReload() {
        val tempDir = Files.createTempDirectory("qingping_custom_ocr_store_test").toFile()
        try {
            val store = RuleGovernanceStore(tempDir)
            assertTrue(store.loadLocalCustomOcrRules(baseConfig).isEmpty())

            val rules = listOf(
                CustomOcrRule(
                    packageName = "com.example.news",
                    appName = "示例新闻",
                    skipKeywords = listOf("直接进入"),
                    adEvidenceKeywords = listOf("品牌赞助"),
                    regionHint = OcrRegionHint.TOP_RIGHT
                ),
                CustomOcrRule(
                    packageName = null,
                    appName = "",
                    skipKeywords = listOf("关闭开屏"),
                    regionHint = OcrRegionHint.ANY_TOP
                )
            )
            assertTrue(store.saveLocalCustomOcrRules(rules))
            assertFalse(File(tempDir, "custom_ocr_rules.json.tmp").exists())

            val loaded = store.loadLocalCustomOcrRules(baseConfig)
            assertEquals(2, loaded.size)
            assertEquals("com.example.news", loaded[0].packageName)
            assertNull(loaded[1].packageName)

            val merged = RuleMerger.merge(
                builtinConfig = baseConfig,
                externalBundle = null,
                disabledRuleKeys = emptySet(),
                localCustomOcrRules = loaded
            )
            assertEquals(2, merged.localCustomOcrRules.size)
            assertEquals(2, merged.effectiveCustomOcrRules.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun engineMatchesCustomSkipAndEvidenceRulesWhileHonoringAllSafetyVetoes() {
        val customSkipRule = CustomOcrRule(
            packageName = "com.example.custom",
            skipKeywords = listOf("直接进入"),
            adEvidenceKeywords = listOf("独家冠名"),
            regionHint = OcrRegionHint.BOTTOM_RIGHT
        )

        val enterBtn = OcrTextBlock(id = 1, text = "3s 直接进入", bounds = OcrRect(820, 2060, 1020, 2140))
        val customEvidence = OcrTextBlock(id = 2, text = "独家冠名呈现", bounds = OcrRect(120, 1980, 420, 2040))
        val pillShape = ButtonShapeEvidence(
            shapeKind = ButtonShapeKind.PILL,
            hasDistinctContainer = true,
            contrastRatio = 2.5f,
            interiorUniformity = 0.8f,
            edgeContinuity = 0.8f,
            containerBounds = OcrRect(800, 2050, 1040, 2150)
        )

        // 1. Custom skip + custom ad evidence in matching BOTTOM_RIGHT region -> TapTarget
        val candidates = engine.findSkipCandidates(
            textBlocks = listOf(enterBtn, customEvidence),
            screenWidth = 1080,
            screenHeight = 2400,
            customOcrRules = listOf(customSkipRule),
            packageName = "com.example.custom"
        )
        assertEquals(1, candidates.size)
        assertEquals(CandidateKind.CUSTOM_SKIP, candidates.first().kind)

        val hit = engine.evaluate(
            OcrScreenContext(
                packageName = "com.example.custom",
                activityName = "com.example.custom.MainActivity",
                screenWidth = 1080,
                screenHeight = 2400,
                textBlocks = listOf(enterBtn, customEvidence),
                shapeByBlockId = mapOf(1 to pillShape),
                customOcrRules = listOf(customSkipRule)
            )
        )
        assertTrue("Expected TapTarget, got $hit", hit is OcrMatchDecision.TapTarget)
        val tap = hit as OcrMatchDecision.TapTarget
        assertEquals("OCR:自定义跳过", tap.ruleLabel)
        assertEquals(920, tap.tapX)
        assertEquals(2100, tap.tapY)
        assertTrue("custom_ad_evidence" in tap.evidenceTags)

        // 2. Missing ad evidence -> NoAction("missing_ad_evidence")
        val noEvidence = engine.evaluate(
            OcrScreenContext(
                packageName = "com.example.custom",
                activityName = "com.example.custom.MainActivity",
                screenWidth = 1080,
                screenHeight = 2400,
                textBlocks = listOf(enterBtn),
                customOcrRules = listOf(customSkipRule)
            )
        )
        assertEquals(OcrMatchDecision.NoAction("missing_ad_evidence"), noEvidence)

        // 3. Wrong region -> NoAction("no_skip_candidate")
        val topLeftBtn = OcrTextBlock(id = 1, text = "直接进入", bounds = OcrRect(60, 100, 240, 170))
        val wrongRegion = engine.evaluate(
            OcrScreenContext(
                packageName = "com.example.custom",
                activityName = "com.example.custom.MainActivity",
                screenWidth = 1080,
                screenHeight = 2400,
                textBlocks = listOf(topLeftBtn, customEvidence),
                customOcrRules = listOf(customSkipRule)
            )
        )
        assertEquals(OcrMatchDecision.NoAction("no_skip_candidate"), wrongRegion)

        // 4. Protected UI / onboarding / normal app nav still block custom skip
        val onboarding = engine.evaluate(
            OcrScreenContext(
                packageName = "com.example.custom",
                activityName = "com.example.custom.MainActivity",
                screenWidth = 1080,
                screenHeight = 2400,
                textBlocks = listOf(
                    enterBtn,
                    customEvidence,
                    OcrTextBlock(id = 3, text = "同意并继续隐私政策", bounds = OcrRect(240, 1200, 840, 1280))
                ),
                customOcrRules = listOf(customSkipRule)
            )
        )
        assertEquals(OcrMatchDecision.NoAction("onboarding_or_consent_ui_detected"), onboarding)

        // 5. Custom ad evidence unlocks built-in plain "跳过"
        val plainSkip = OcrTextBlock(id = 10, text = "跳过", bounds = OcrRect(880, 110, 1010, 175))
        val plainSkipShape = ButtonShapeEvidence(
            shapeKind = ButtonShapeKind.PILL,
            hasDistinctContainer = true,
            contrastRatio = 2.4f,
            interiorUniformity = 0.8f,
            edgeContinuity = 0.8f,
            containerBounds = OcrRect(860, 100, 1030, 185)
        )
        val unlocked = engine.evaluate(
            OcrScreenContext(
                packageName = "com.example.custom",
                activityName = "com.example.custom.MainActivity",
                screenWidth = 1080,
                screenHeight = 2400,
                textBlocks = listOf(plainSkip, customEvidence),
                shapeByBlockId = mapOf(10 to plainSkipShape),
                customOcrRules = listOf(customSkipRule)
            )
        )
        assertTrue("Expected custom ad evidence to unlock plain skip, got $unlocked", unlocked is OcrMatchDecision.TapTarget)
        assertTrue("custom_ad_evidence" in (unlocked as OcrMatchDecision.TapTarget).evidenceTags)

        // 6. diagnose() returns structured plain-Chinese explanation & block sets
        val diag = engine.diagnose(
            OcrScreenContext(
                packageName = "com.example.custom",
                activityName = "com.example.custom.MainActivity",
                screenWidth = 1080,
                screenHeight = 2400,
                textBlocks = listOf(enterBtn),
                customOcrRules = listOf(customSkipRule)
            )
        )
        assertEquals(OcrMatchDecision.NoAction("missing_ad_evidence"), diag.decision)
        assertFalse(diag.hasAdEvidence)
        assertTrue(1 in diag.candidateBlockIds)
        assertTrue(diag.matchedAdEvidenceBlockIds.isEmpty())
        assertTrue(diag.plainReason.contains("广告特征"))
        assertTrue(diag.suggestion.contains("广告特征词"))

        // 7. inferFromBounds aligns with regions
        assertEquals(OcrRegionHint.TOP_RIGHT, OcrRegionHint.inferFromBounds(OcrRect(860, 100, 1020, 170), 1080, 2400))
        assertEquals(OcrRegionHint.TOP_LEFT, OcrRegionHint.inferFromBounds(OcrRect(60, 100, 220, 170), 1080, 2400))
        assertEquals(OcrRegionHint.TOP_CENTER, OcrRegionHint.inferFromBounds(OcrRect(440, 100, 640, 170), 1080, 2400))
        assertEquals(OcrRegionHint.BOTTOM_RIGHT, OcrRegionHint.inferFromBounds(OcrRect(820, 2060, 1020, 2140), 1080, 2400))

        // 8. Overlapping full-frame + 2x corner-crop duplicate custom skip candidates subsume cleanly
        val topRightRule = CustomOcrRule(
            packageName = "com.example.custom",
            skipKeywords = listOf("直接进入"),
            adEvidenceKeywords = listOf("独家冠名"),
            regionHint = OcrRegionHint.TOP_RIGHT
        )
        val fullFrameSkip = OcrTextBlock(id = 20, text = "直接进入", bounds = OcrRect(810, 128, 1002, 192))
        val cornerCropSkip = OcrTextBlock(id = 21, text = "直接进入 3s", bounds = OcrRect(808, 126, 1018, 195))
        val dedupCandidates = engine.findSkipCandidates(
            textBlocks = listOf(fullFrameSkip, cornerCropSkip, customEvidence),
            screenWidth = 1080,
            screenHeight = 2400,
            customOcrRules = listOf(topRightRule),
            packageName = "com.example.custom"
        )
        assertEquals(1, dedupCandidates.size)
        assertEquals(21, dedupCandidates.first().id)

        val dedupDecision = engine.evaluate(
            OcrScreenContext(
                packageName = "com.example.custom",
                activityName = "com.example.custom.MainActivity",
                screenWidth = 1080,
                screenHeight = 2400,
                textBlocks = listOf(fullFrameSkip, cornerCropSkip, customEvidence),
                customOcrRules = listOf(topRightRule)
            )
        )
        assertTrue("Expected TapTarget after subsuming corner-crop duplicate, got $dedupDecision", dedupDecision is OcrMatchDecision.TapTarget)
    }
}
