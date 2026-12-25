package com.qingping.app.engine

import com.qingping.app.engine.rules.ExternalRuleParserAndValidator
import com.qingping.app.engine.rules.ExternalRuleJsonCodec
import com.qingping.app.engine.rules.RuleMerger
import com.qingping.app.model.AppConfig
import com.qingping.app.model.RuleSource
import org.junit.Assert.*
import org.junit.Test

class ScopedRuleTest {
    private val pkg = "example.reader"
    private val activity = "$pkg.SplashActivity"
    private val id = "$pkg:id/splash_skip"
    private val evidence = "$pkg:id/ad_image"
    private val rule = """{"packageName":"$pkg","appName":"Fixture","viewIds":["$id"],"scope":{"activityName":"$activity","versionName":"1.0","evidenceViewId":"$evidence"}}"""
    private val base = SkipRuleConfig(globalSkipKeywords = emptyList(), excludedSkipPhrases = listOf("跳过登录"),
        jumpDialogHints = emptyList(), jumpDialogSafeTargetHints = emptyList(), jumpDialogCancelLabels = emptyList(),
        defaultSafeBridgePackages = emptySet(), appRulesByPackage = emptyMap())
    private fun parse(rules: String = rule, fields: String = "", config: SkipRuleConfig = base) =
        ExternalRuleParserAndValidator.parseAndValidate("""{"schemaVersion":2,"appRules":[$rules]$fields}""", config)
    private val target = UiNodeSnapshot(0, id, "跳过", null, "android.widget.TextView", UiRect(850, 110, 1010, 180),
        true, true, true, -1, childCount = 0)
    private val badge = UiNodeSnapshot(1, evidence, "广告", null, "android.widget.TextView", UiRect(100, 1000, 180, 1040),
        false, true, true, -1)
    private fun match(nodes: List<UiNodeSnapshot> = listOf(target, badge), owner: String = pkg,
                      scope: String? = activity, actual: String = activity, window: Boolean = true, version: String? = "1.0"): MatchDecision {
        val cfg = RuleMerger.merge(base, parse().candidateBundle, emptySet()).effectiveConfig
        return SkipRuleMatcher(cfg).findMatch(owner, actual, nodes, 1080, 2400, true, false,
            withinSplashWindow = window, scopedLaunchActivity = scope, scopedAppVersion = version)
    }
    private fun decision(nodes: List<UiNodeSnapshot> = listOf(target, badge), owner: String = pkg,
                         scope: String? = activity, actual: String = activity, window: Boolean = true, version: String? = "1.0"): Boolean {
        return (match(nodes, owner, scope, actual, window, version) as? MatchDecision.ClickNode)?.scopedRule == true
    }
    @Test fun preservesScopeThroughStorageAndMerge() {
        val bundle = requireNotNull(parse().candidateBundle)
        assertEquals(2, bundle.schemaVersion)
        val restored = ExternalRuleJsonCodec.fromStorageJson(ExternalRuleJsonCodec.toJson(bundle))
        assertEquals(bundle, restored)
        assertEquals(activity, RuleMerger.merge(base, restored, emptySet()).effectiveConfig.appRulesByPackage[pkg]?.scopedSplash?.activityName)
    }

    @Test fun rejectsUnknownProtectedAndInvalidRulesWhileAllowingFlexibleV2() {
        for (bad in listOf(
            rule.dropLast(1) + ""","action":"tap"}""",
            rule.replace(pkg, "com.android.settings"),
            rule.replace(""""evidenceViewId":"$evidence"""", """"evidenceViewId":"$id""""),
            rule.replace(""""versionName":"1.0"""", """"extraScope":"bad"""")
        )) assertNull(bad, parse(bad).candidateBundle)
        assertNull(parse(fields = ""","unknown":1""").candidateBundle)

        // Flexible v2: optional version/activity/evidence, non-skip/obfuscated viewIds, multiple viewIds, keywords, and HomeActivity
        val flexibleJson = """
            {"packageName":"$pkg","appName":"Flex","viewIds":["$pkg:id/a1","$pkg:id/btn_close"],"keywords":["跳过广告"],"scope":{"activityName":"$pkg.HomeActivity"}},
            {"packageName":"example.unscoped","appName":"Unscoped","viewIds":["example.unscoped:id/x9"]}
        """.trimIndent()
        val flexPreview = parse(flexibleJson)
        assertEquals(2, flexPreview.acceptedCount)
        assertTrue(flexPreview.rejectedEntries.isEmpty())
        val flexBundle = requireNotNull(flexPreview.candidateBundle)
        assertEquals("$pkg.HomeActivity", flexBundle.rules[0].scopedSplash?.activityName)
        assertNull(flexBundle.rules[0].scopedSplash?.versionName)
        assertNull(flexBundle.rules[0].scopedSplash?.evidenceViewId)
        assertNull(flexBundle.rules[1].scopedSplash)

        // Partial invalid / duplicate entry only skips the bad entry instead of rejecting the whole file
        val dupPreview = parse("$rule,$rule")
        assertEquals(1, dupPreview.acceptedCount)
        assertEquals(1, dupPreview.rejectedEntries.size)
        assertNotNull(dupPreview.candidateBundle)

        // v2 rules conflicting with built-in packages are allowed to override built-ins with conflict notice
        val builtin = AppSkipRule(pkg, "built-in", setOf("$pkg:id/old_skip"))
        val config = base.copy(appRulesByPackage = mapOf(pkg to builtin))
        val conflictPreview = parse(config = config)
        assertEquals(1, conflictPreview.acceptedCount)
        assertEquals(listOf(pkg), conflictPreview.conflictingPackages)
        val merged = RuleMerger.merge(config, conflictPreview.candidateBundle, emptySet())
        assertEquals(setOf(id), merged.effectiveConfig.appRulesByPackage[pkg]?.viewIds)
    }

    @Test fun scopedMatchingRespectsConfiguredConstraintsAndRelaxesWidgetShape() {
        assertTrue(decision())
        assertTrue(decision(listOf(target.copy(text = " 跳过 02 "), badge)))
        // Non-leaf widget and non-self-clickable child with clickable parent are now supported
        assertTrue(decision(listOf(target.copy(childCount = 1), badge)))
        val container = UiNodeSnapshot(0, null, null, null, "android.widget.FrameLayout", UiRect(840, 100, 1020, 190),
            true, true, true, -1, childCount = 1)
        val childTarget = target.copy(index = 1, isClickable = false, parentIndex = 0, text = null)
        assertTrue(decision(listOf(container, childTarget, badge.copy(index = 2))))

        // Safety boundaries and explicitly configured scope constraints still hold
        assertFalse(decision(owner = "other.reader"))
        assertFalse(decision(scope = null))
        assertFalse(decision(actual = "$pkg.HomeActivity"))
        assertFalse(decision(window = false))
        assertFalse(decision(version = "2.0"))
        assertFalse(decision(version = null))
        assertFalse(decision(listOf(target, badge.copy(viewId = null))))
        assertFalse(decision(listOf(target)))
        assertFalse(decision(listOf(target.copy(text = "跳过登录"), badge)))
        assertFalse(decision(listOf(target.copy(viewId = "$id-other"), badge)))
        assertFalse(decision(listOf(target, badge, target.copy(index = 2))))
        assertEquals(MatchDecision.None, match(listOf(target, badge, badge.copy(index = 2, text = "确认支付"))))
        assertEquals(MatchDecision.None, match(listOf(target.copy(text = "跳过登录"), badge)))
        assertEquals(RuleSource.EXTERNAL, (match() as? MatchDecision.ClickNode)?.ruleSource)

        // Optional scope: when versionName and evidenceViewId are omitted, any version & without evidenceViewId matches
        val looseRule = """{"packageName":"$pkg","appName":"Loose","viewIds":["$pkg:id/a1"],"scope":{"activityName":".MainActivity"}}"""
        val looseCfg = RuleMerger.merge(base, parse(looseRule).candidateBundle, emptySet()).effectiveConfig
        val looseMatch = SkipRuleMatcher(looseCfg).findMatch(
            pkg, "$pkg.MainActivity",
            listOf(target.copy(viewId = "$pkg:id/a1", text = null)),
            1080, 2400, true, false,
            withinSplashWindow = true,
            scopedLaunchActivity = "$pkg.MainActivity",
            scopedAppVersion = "9.9.9"
        ) as? MatchDecision.ClickNode
        assertTrue(looseMatch?.scopedRule == true)
        assertEquals(RuleSource.EXTERNAL, looseMatch?.ruleSource)
    }

    @Test fun checkedInPackImportsExactlyThreeWithoutOverridingBuiltins() {
        val file = java.io.File("../rules/packs/clearscreen/splash-v2.json")
        val builtins = java.io.File("src/main/assets/skip_rules.json").readText()
        val packages = Regex(""""packageName"\s*:\s*"([^"]+)"""").findAll(builtins).map { it.groupValues[1] }.toSet()
        assertEquals(24, packages.size)
        val cfg = base.copy(appRulesByPackage = packages.associateWith { AppSkipRule(it, it) })
        val result = ExternalRuleParserAndValidator.parseAndValidate(file.readText(), cfg)
        assertEquals(3, result.acceptedCount)
        assertTrue(result.rejectedEntries.isEmpty())
        assertEquals(27, RuleMerger.merge(cfg, result.candidateBundle, emptySet()).activeCount)
    }

    @Test fun oneAttemptEvenOnFailureUntilNextLaunch() {
        val guard = MisTapJumpGuard()
        val config = AppConfig()
        fun enter(p: String, t: Long) = guard.onForegroundPackageChanged(p, t, config, emptySet(), setOf("example.launcher"))
        enter(pkg, 100)
        assertTrue(guard.reserveScopedAttempt(pkg, 200))
        assertFalse(guard.reserveScopedAttempt(pkg, 300))
        enter(pkg, 400)
        assertFalse(guard.reserveScopedAttempt(pkg, 450))
        guard.onSystemUiInterrupt()
        assertFalse(guard.reserveScopedAttempt(pkg, 500))
        enter("example.launcher", 700)
        enter(pkg, 800)
        assertTrue(guard.reserveScopedAttempt(pkg, 900))
    }
}
