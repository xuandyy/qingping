package com.qingping.app.engine

import com.qingping.app.data.RuleGovernanceStore
import com.qingping.app.engine.rules.ExternalRuleBundle
import com.qingping.app.engine.rules.ExternalRuleJsonCodec
import com.qingping.app.engine.rules.ExternalRuleParserAndValidator
import com.qingping.app.engine.rules.RuleMerger
import com.qingping.app.engine.rules.ruleKeyFor
import com.qingping.app.model.RuleSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RuleGovernanceTest {

    private fun sampleBuiltinConfig(): SkipRuleConfig = SkipRuleConfig(
        version = 2,
        globalSkipKeywords = listOf("跳过", "跳过广告", "关闭广告", "Skip"),
        excludedSkipPhrases = listOf(
            "跳过此步骤",
            "跳过此项",
            "跳过当前",
            "跳过登录",
            "跳过更新",
            "不要跳过"
        ),
        jumpDialogHints = listOf("打开外部应用", "即将离开", "前往淘宝"),
        jumpDialogSafeTargetHints = listOf("支付宝", "微信", "云闪付", "银行"),
        jumpDialogCancelLabels = listOf("取消", "拒绝", "留在当前应用"),
        defaultSafeBridgePackages = setOf("com.qingping.app", "com.tencent.mm", "com.android.settings"),
        appRulesByPackage = linkedMapOf(
            "com.sina.weibo" to AppSkipRule(
                packageName = "com.sina.weibo",
                appName = "微博",
                viewIds = setOf("com.sina.weibo:id/btn_skip"),
                keywords = listOf("跳过", "跳过广告")
            ),
            "tv.danmaku.bili" to AppSkipRule(
                packageName = "tv.danmaku.bili",
                appName = "哔哩哔哩",
                viewIds = setOf("tv.danmaku.bili:id/skip"),
                keywords = listOf("跳过")
            )
        )
    )

    @Test
    fun validQingPingJsonImportSucceedsAndDetectsConflicts() {
        val raw = """
            {
              "schemaVersion": 1,
              "bundleName": "社区开屏规则",
              "bundleVersion": "2026.12",
              "appRules": [
                {
                  "packageName": "com.sina.weibo",
                  "appName": "微博外部版",
                  "viewIds": ["com.sina.weibo:id/custom_skip"],
                  "keywords": ["跳过广告", "Skip"]
                },
                {
                  "packageName": "com.example.reader",
                  "appName": "示例阅读",
                  "viewIds": ["com.example.reader:id/splash_skip"],
                  "keywords": ["关闭广告", "跳过开屏"]
                }
              ]
            }
        """.trimIndent()

        val preview = ExternalRuleParserAndValidator.parseAndValidate(
            rawJson = raw,
            builtinConfig = sampleBuiltinConfig(),
            nowMs = 1_700_000_000_000L
        )

        assertNull(preview.fatalError)
        assertEquals("社区开屏规则", preview.bundleName)
        assertEquals("2026.12", preview.bundleVersion)
        assertEquals(2, preview.acceptedCount)
        assertTrue(preview.rejectedEntries.isEmpty())
        assertEquals(listOf("com.sina.weibo"), preview.conflictingPackages)

        val bundle = preview.candidateBundle
        assertNotNull(bundle)
        assertEquals(1, bundle!!.schemaVersion)
        assertEquals(1_700_000_000_000L, bundle.importedAtMs)
        assertEquals(2, bundle.rules.size)
        assertEquals(setOf("com.sina.weibo:id/custom_skip"), bundle.rules[0].viewIds)
        assertEquals(listOf("关闭广告", "跳过开屏"), bundle.rules[1].keywords)
        assertNull(bundle.rules[0].tapPoint)
    }

    @Test
    fun rejectsGkdAndOtherNonQingPingFormats() {
        val gkdJson = """
            {
              "id": 123,
              "name": "GKD Subscription",
              "apps": [
                {
                  "id": "com.example.app",
                  "groups": []
                }
              ]
            }
        """.trimIndent()

        val gkdPreview = ExternalRuleParserAndValidator.parseAndValidate(
            rawJson = gkdJson,
            builtinConfig = sampleBuiltinConfig()
        )
        assertNotNull(gkdPreview.fatalError)
        assertTrue(gkdPreview.fatalError!!.contains("GKD"))
        assertNull(gkdPreview.candidateBundle)
        assertEquals(0, gkdPreview.acceptedCount)

        val unknownPreview = ExternalRuleParserAndValidator.parseAndValidate(
            rawJson = """{"version": 1, "items": []}""",
            builtinConfig = sampleBuiltinConfig()
        )
        assertNotNull(unknownPreview.fatalError)
        assertNull(unknownPreview.candidateBundle)
    }

    @Test
    fun enforcesSizeAndRuleCountHardLimits() {
        val oversizedPadding = "a".repeat(ExternalRuleParserAndValidator.MAX_RAW_BYTES + 64)
        val oversizedJson = """{"bundleName":"$oversizedPadding","appRules":[]}"""
        val sizePreview = ExternalRuleParserAndValidator.parseAndValidate(
            rawJson = oversizedJson,
            builtinConfig = sampleBuiltinConfig()
        )
        assertNotNull(sizePreview.fatalError)
        assertTrue(sizePreview.fatalError!!.contains("1 MB"))
        assertNull(sizePreview.candidateBundle)

        val tooManyRules = (1..501).joinToString(",") { idx ->
            """{"packageName":"com.example.app$idx","appName":"App$idx","keywords":["跳过"]}"""
        }
        val countPreview = ExternalRuleParserAndValidator.parseAndValidate(
            rawJson = """{"appRules":[$tooManyRules]}""",
            builtinConfig = sampleBuiltinConfig()
        )
        assertNotNull(countPreview.fatalError)
        assertTrue(countPreview.fatalError!!.contains("500"))
        assertNull(countPreview.candidateBundle)

        val tooManyViewIds = (1..21).joinToString(",") { "\"com.example.many:id/skip_$it\"" }
        val tooManyKeywords = (1..11).joinToString(",") { "\"跳过$it\"" }
        val perRuleLimitJson = """
            {
              "appRules": [
                {"packageName": "com.example.manyids", "viewIds": [$tooManyViewIds]},
                {"packageName": "com.example.manykws", "keywords": [$tooManyKeywords]}
              ]
            }
        """.trimIndent()
        val perRulePreview = ExternalRuleParserAndValidator.parseAndValidate(
            rawJson = perRuleLimitJson,
            builtinConfig = sampleBuiltinConfig()
        )
        assertEquals(0, perRulePreview.acceptedCount)
        assertEquals(2, perRulePreview.rejectedEntries.size)
        assertNull(perRulePreview.candidateBundle)
    }

    @Test
    fun rejectsAnyRuleContainingTapPoint() {
        val raw = """
            {
              "appRules": [
                {
                  "packageName": "com.example.tap",
                  "appName": "带坐标规则",
                  "viewIds": ["com.example.tap:id/skip_btn"],
                  "keywords": ["跳过"],
                  "tapPoint": {
                    "xRatio": 0.9,
                    "yRatio": 0.1,
                    "activityHint": "SplashActivity"
                  }
                },
                {
                  "packageName": "com.example.safe",
                  "appName": "安全规则",
                  "viewIds": ["com.example.safe:id/skip_btn"],
                  "keywords": ["跳过广告"]
                }
              ]
            }
        """.trimIndent()

        val preview = ExternalRuleParserAndValidator.parseAndValidate(
            rawJson = raw,
            builtinConfig = sampleBuiltinConfig()
        )

        assertNull(preview.fatalError)
        assertEquals(1, preview.acceptedCount)
        assertEquals(1, preview.rejectedEntries.size)
        assertEquals("com.example.tap", preview.rejectedEntries[0].packageName)
        assertTrue(preview.rejectedEntries[0].reason.contains("tapPoint"))
        assertEquals(listOf("com.example.safe"), preview.candidateBundle!!.rules.map { it.packageName })
    }

    @Test
    fun rejectsDangerousExcludedAndCueMissingKeywordsAndInvalidViewIds() {
        val raw = """
            {
              "appRules": [
                {"packageName": "com.example.d1", "keywords": ["确定", "确认支付", "同意", "允许跳过"]},
                {"packageName": "com.example.d2", "keywords": ["登录", "注册", "下载", "安装", "打开"]},
                {"packageName": "com.example.d3", "keywords": ["立即跳过", "继续", "下一步", "完成", "删除", "卸载"]},
                {"packageName": "com.example.d4", "keywords": ["购买", "开通", "领取", "微信", "支付宝", "银行"]},
                {"packageName": "com.example.d5", "keywords": ["关闭", "取消", "返回", "跳过登录", "跳过验证", "跳过引导"]},
                {"packageName": "com.example.excluded", "keywords": ["跳过此步骤", "跳过更新"]},
                {"packageName": "com.example.nocue", "keywords": ["点这里", "去看看"]},
                {"packageName": "com.example.badlen", "keywords": ["跳", "跳过这个超级长的开屏广告倒计时"]},
                {"packageName": "com.example.badid", "viewIds": ["com.example.badid:id/skip*", "bad id", "only_name"]},
                {"packageName": "com.example.dup", "keywords": ["跳过广告"]},
                {"packageName": "com.example.dup", "keywords": ["跳过开屏"]}
              ]
            }
        """.trimIndent()

        val preview = ExternalRuleParserAndValidator.parseAndValidate(
            rawJson = raw,
            builtinConfig = sampleBuiltinConfig()
        )

        assertNull(preview.fatalError)
        assertEquals(1, preview.acceptedCount)
        assertEquals(10, preview.rejectedEntries.size)
        assertEquals(listOf("com.example.dup"), preview.candidateBundle!!.rules.map { it.packageName })
        assertEquals(listOf("跳过广告"), preview.candidateBundle.rules[0].keywords)
    }

    @Test
    fun rejectsProtectedSystemPaymentSelfAndInvalidPackages() {
        val blockedPackages = listOf(
            "com.qingping.app",
            "android",
            "com.android.systemui",
            "com.android.settings",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.intentresolver",
            "com.tencent.mm",
            "com.eg.android.AlipayGphone",
            "com.unionpay",
            "com.icbc.bank.mobile",
            "com.vendor.wallet.app",
            "com.fast.payclient",
            "com.miui.securitycenter",
            "com.android.keyguard",
            "com.sohu.inputmethod.sogou",
            "invalidpkg",
            "123.bad.pkg"
        )

        val entries = blockedPackages.joinToString(",") { pkg ->
            """{"packageName":"$pkg","keywords":["跳过"]}"""
        }
        val preview = ExternalRuleParserAndValidator.parseAndValidate(
            rawJson = """{"appRules":[$entries]}""",
            builtinConfig = sampleBuiltinConfig()
        )

        assertNull(preview.fatalError)
        assertEquals(0, preview.acceptedCount)
        assertEquals(blockedPackages.size, preview.rejectedEntries.size)
        assertNull(preview.candidateBundle)
    }

    @Test
    fun builtinSafetyListsRemainImmutableAfterImportAndMerge() {
        val builtin = sampleBuiltinConfig()
        val raw = """
            {
              "bundleName": "尝试覆盖安全词表",
              "bundleVersion": "1.0",
              "globalSkipKeywords": ["确定", "支付"],
              "excludedSkipPhrases": [],
              "jumpDialogHints": [],
              "jumpDialogSafeTargetHints": [],
              "jumpDialogCancelLabels": [],
              "defaultSafeBridgePackages": [],
              "appRules": [
                {
                  "packageName": "com.example.video",
                  "appName": "示例视频",
                  "keywords": ["跳过广告"]
                }
              ]
            }
        """.trimIndent()

        val preview = ExternalRuleParserAndValidator.parseAndValidate(raw, builtin)
        assertNotNull(preview.fatalError)
        assertNull(preview.candidateBundle)

        val merged = RuleMerger.merge(
            builtinConfig = builtin,
            externalBundle = preview.candidateBundle,
            disabledRuleKeys = emptySet()
        )

        assertEquals(builtin.globalSkipKeywords, merged.effectiveConfig.globalSkipKeywords)
        assertEquals(builtin.excludedSkipPhrases, merged.effectiveConfig.excludedSkipPhrases)
        assertEquals(builtin.jumpDialogHints, merged.effectiveConfig.jumpDialogHints)
        assertEquals(builtin.jumpDialogSafeTargetHints, merged.effectiveConfig.jumpDialogSafeTargetHints)
        assertEquals(builtin.jumpDialogCancelLabels, merged.effectiveConfig.jumpDialogCancelLabels)
        assertEquals(builtin.defaultSafeBridgePackages, merged.effectiveConfig.defaultSafeBridgePackages)
        assertEquals(2, merged.activeCount)
    }

    @Test
    fun externalTakesPrecedenceOnConflictAndFallsBackToBuiltinWhenDisabled() {
        val builtin = sampleBuiltinConfig()
        val externalBundle = ExternalRuleBundle(
            schemaVersion = 1,
            bundleName = "测试外部包",
            bundleVersion = "1.2",
            importedAtMs = 1_700_000_000_123L,
            rules = listOf(
                AppSkipRule(
                    packageName = "com.sina.weibo",
                    appName = "微博外部规则",
                    viewIds = setOf("com.sina.weibo:id/ext_skip"),
                    keywords = listOf("跳过广告")
                ),
                AppSkipRule(
                    packageName = "com.example.music",
                    appName = "示例音乐",
                    viewIds = setOf("com.example.music:id/skip"),
                    keywords = listOf("跳过")
                )
            )
        )

        val enabledState = RuleMerger.merge(
            builtinConfig = builtin,
            externalBundle = externalBundle,
            disabledRuleKeys = emptySet()
        )

        assertEquals(2, enabledState.builtinCount)
        assertEquals(2, enabledState.externalCount)
        assertEquals(0, enabledState.disabledCount)
        assertEquals(1, enabledState.conflictCount)
        assertEquals(3, enabledState.activeCount)
        assertEquals("测试外部包", enabledState.externalBundleName)
        assertEquals("1.2", enabledState.externalBundleVersion)
        assertEquals(1_700_000_000_123L, enabledState.externalImportedAtMs)

        // External overrides builtin for com.sina.weibo
        val activeWeibo = enabledState.effectiveConfig.appRulesByPackage["com.sina.weibo"]!!
        assertEquals("微博外部规则", activeWeibo.appName)
        assertEquals(setOf("com.sina.weibo:id/ext_skip"), activeWeibo.viewIds)

        val governedBuiltinWeibo = enabledState.governedRules.first {
            it.source == RuleSource.BUILTIN && it.packageName == "com.sina.weibo"
        }
        val governedExternalWeibo = enabledState.governedRules.first {
            it.source == RuleSource.EXTERNAL && it.packageName == "com.sina.weibo"
        }
        assertTrue(governedBuiltinWeibo.overriddenByExternal)
        assertTrue(governedExternalWeibo.conflictsWithBuiltin)
        assertFalse(governedExternalWeibo.overriddenByExternal)

        // Disabling the external rule falls back to builtin automatically
        val fallbackState = RuleMerger.merge(
            builtinConfig = builtin,
            externalBundle = externalBundle,
            disabledRuleKeys = setOf(ruleKeyFor(RuleSource.EXTERNAL, "com.sina.weibo"))
        )

        assertEquals(1, fallbackState.disabledCount)
        assertEquals(1, fallbackState.conflictCount)
        assertEquals(3, fallbackState.activeCount)
        val fallbackWeibo = fallbackState.effectiveConfig.appRulesByPackage["com.sina.weibo"]!!
        assertEquals("微博", fallbackWeibo.appName)
        assertEquals(setOf("com.sina.weibo:id/btn_skip"), fallbackWeibo.viewIds)

        val fallbackBuiltinEntry = fallbackState.governedRules.first {
            it.source == RuleSource.BUILTIN && it.packageName == "com.sina.weibo"
        }
        assertFalse(fallbackBuiltinEntry.overriddenByExternal)

        // Disabling both removes com.sina.weibo from effective config
        val bothDisabledState = RuleMerger.merge(
            builtinConfig = builtin,
            externalBundle = externalBundle,
            disabledRuleKeys = setOf(
                ruleKeyFor(RuleSource.EXTERNAL, "com.sina.weibo"),
                ruleKeyFor(RuleSource.BUILTIN, "com.sina.weibo")
            )
        )
        assertEquals(2, bothDisabledState.disabledCount)
        assertEquals(2, bothDisabledState.activeCount)
        assertNull(bothDisabledState.effectiveConfig.appRulesByPackage["com.sina.weibo"])
    }

    @Test
    fun codecRoundTripAndStorePersistenceWorkCleanly() {
        val original = ExternalRuleBundle(
            schemaVersion = 1,
            bundleName = "我的\"规则\"包\\测试",
            bundleVersion = "3.0.1",
            importedAtMs = 1_735_000_000_456L,
            rules = listOf(
                AppSkipRule(
                    packageName = "com.example.news",
                    appName = "新闻客户端",
                    viewIds = setOf("com.example.news:id/btn_skip", "com.example.news:id/tv_skip"),
                    keywords = listOf("跳过", "跳过广告", "关闭广告")
                ),
                AppSkipRule(
                    packageName = "com.example.comic",
                    appName = "漫画",
                    viewIds = emptySet(),
                    keywords = listOf("Skip")
                )
            )
        )

        val encoded = ExternalRuleJsonCodec.toJson(original)
        assertFalse(encoded.contains("tapPoint"))
        val decoded = ExternalRuleJsonCodec.fromStorageJson(encoded)
        assertEquals(original, decoded)

        val tempDir = Files.createTempDirectory("qingping_rule_store_test").toFile()
        try {
            val store = RuleGovernanceStore(tempDir)
            assertNull(store.loadExternalBundle())
            assertTrue(store.saveExternalBundle(original))
            assertFalse(File(tempDir, "external_rules.json.tmp").exists())
            assertEquals(original, store.loadExternalBundle())
            assertTrue(store.clearExternalBundle())
            assertNull(store.loadExternalBundle())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun storageReloadAppliesBuiltinExcludedPhrasesConsistentlyForV1AndV2() {
        val stricterBuiltin = SkipRuleConfig(
            globalSkipKeywords = listOf("跳过"),
            excludedSkipPhrases = listOf("跳过专属页"),
            jumpDialogHints = emptyList(),
            jumpDialogSafeTargetHints = emptyList(),
            jumpDialogCancelLabels = emptyList(),
            defaultSafeBridgePackages = emptySet(),
            appRulesByPackage = emptyMap()
        )

        for (schemaVersion in listOf(1, 2)) {
            val stored = ExternalRuleBundle(
                schemaVersion = schemaVersion,
                bundleName = "重读一致性包",
                bundleVersion = "1.0",
                importedAtMs = 1_735_000_000_000L,
                rules = listOf(
                    AppSkipRule(
                        packageName = "com.example.reload",
                        appName = "重读测试",
                        viewIds = emptySet(),
                        keywords = listOf("跳过专属页")
                    )
                )
            )
            val json = ExternalRuleJsonCodec.toJson(stored)
            // Without builtin excluded phrases it decodes; with stricter builtin baseline it is rejected identically to import preview.
            assertNotNull(ExternalRuleJsonCodec.fromStorageJson(json))
            assertNull(ExternalRuleJsonCodec.fromStorageJson(json, stricterBuiltin))
        }
    }

    @Test
    fun matcherCarriesStructuredRuleSourceWithoutGuessingFromLabel() {
        val builtin = SkipRuleConfig(
            globalSkipKeywords = listOf("跳过广告"),
            excludedSkipPhrases = listOf("跳过登录"),
            jumpDialogHints = emptyList(),
            jumpDialogSafeTargetHints = emptyList(),
            jumpDialogCancelLabels = emptyList(),
            defaultSafeBridgePackages = emptySet(),
            appRulesByPackage = mapOf(
                "com.example.app" to AppSkipRule(
                    packageName = "com.example.app",
                    appName = "内置应用",
                    viewIds = setOf("com.example.app:id/builtin_skip")
                )
            )
        )
        val externalBundle = ExternalRuleBundle(
            schemaVersion = 2,
            bundleName = "外部包",
            bundleVersion = "1.0",
            importedAtMs = 1_000L,
            rules = listOf(
                AppSkipRule(
                    packageName = "com.example.app",
                    appName = "外部覆盖",
                    viewIds = setOf("com.example.app:id/ext_skip"),
                    keywords = listOf("跳过本页广告")
                )
            )
        )

        val mergedExternal = RuleMerger.merge(builtin, externalBundle, emptySet()).effectiveConfig
        val matcher = SkipRuleMatcher(mergedExternal)

        // 1. External viewId match -> EXTERNAL
        val extIdDecision = matcher.findMatch(
            packageName = "com.example.app",
            activityName = "com.example.app.SplashActivity",
            nodes = listOf(
                UiNodeSnapshot(0, "com.example.app:id/ext_skip", "跳过", null, "android.widget.TextView",
                    UiRect(850, 100, 1020, 170), true, true, true, -1)
            ),
            screenWidth = 1080,
            screenHeight = 2400,
            splashSkipEnabled = true,
            mistapGuardEnabled = false
        ) as? MatchDecision.ClickNode
        assertNotNull(extIdDecision)
        assertEquals(RuleSource.EXTERNAL, extIdDecision?.ruleSource)

        // 2. Same app has enabled external rule, but match comes from built-in global keyword -> BUILTIN
        val globalDecision = matcher.findMatch(
            packageName = "com.example.app",
            activityName = "com.example.app.SplashActivity",
            nodes = listOf(
                UiNodeSnapshot(0, "com.example.app:id/other_view", "跳过广告", null, "android.widget.TextView",
                    UiRect(850, 100, 1020, 170), true, true, true, -1)
            ),
            screenWidth = 1080,
            screenHeight = 2400,
            splashSkipEnabled = true,
            mistapGuardEnabled = false
        ) as? MatchDecision.ClickNode
        assertNotNull(globalDecision)
        assertEquals(RuleSource.BUILTIN, globalDecision?.ruleSource)

        // 3. External-only keyword match -> EXTERNAL
        val extKwDecision = matcher.findMatch(
            packageName = "com.example.app",
            activityName = "com.example.app.SplashAdActivity",
            nodes = listOf(
                UiNodeSnapshot(0, "com.example.app:id/other_view", "跳过本页广告", null, "android.widget.TextView",
                    UiRect(850, 100, 1020, 170), true, true, true, -1)
            ),
            screenWidth = 1080,
            screenHeight = 2400,
            splashSkipEnabled = true,
            mistapGuardEnabled = false
        ) as? MatchDecision.ClickNode
        assertNotNull(extKwDecision)
        assertEquals(RuleSource.EXTERNAL, extKwDecision?.ruleSource)

        // 4. External rule disabled -> falls back to built-in viewId with BUILTIN source
        val fallbackConfig = RuleMerger.merge(
            builtin,
            externalBundle,
            setOf(ruleKeyFor(RuleSource.EXTERNAL, "com.example.app"))
        ).effectiveConfig
        val builtinDecision = SkipRuleMatcher(fallbackConfig).findMatch(
            packageName = "com.example.app",
            activityName = "com.example.app.SplashActivity",
            nodes = listOf(
                UiNodeSnapshot(0, "com.example.app:id/builtin_skip", "跳过", null, "android.widget.TextView",
                    UiRect(850, 100, 1020, 170), true, true, true, -1)
            ),
            screenWidth = 1080,
            screenHeight = 2400,
            splashSkipEnabled = true,
            mistapGuardEnabled = false
        ) as? MatchDecision.ClickNode
        assertNotNull(builtinDecision)
        assertEquals(RuleSource.BUILTIN, builtinDecision?.ruleSource)
    }
}
