package com.qingping.app.engine

import com.qingping.app.engine.rules.ExternalRuleParserAndValidator
import com.qingping.app.engine.rules.ExternalRuleJsonCodec
import com.qingping.app.engine.rules.RuleMerger
import com.qingping.app.model.AppConfig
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
    private fun decision(nodes: List<UiNodeSnapshot> = listOf(target, badge), owner: String = pkg,
                         scope: String? = activity, actual: String = activity, window: Boolean = true, version: String? = "1.0"): Boolean {
        val cfg = RuleMerger.merge(base, parse().candidateBundle, emptySet()).effectiveConfig
        return (SkipRuleMatcher(cfg).findMatch(owner, actual, nodes, 1080, 2400, true, false,
            withinSplashWindow = window, scopedLaunchActivity = scope, scopedAppVersion = version) as? MatchDecision.ClickNode)?.scopedRule == true
    }
    @Test fun preservesScopeThroughStorageAndMerge() {
        val bundle = requireNotNull(parse().candidateBundle)
        assertEquals(2, bundle.schemaVersion)
        val restored = ExternalRuleJsonCodec.fromStorageJson(ExternalRuleJsonCodec.toJson(bundle))
        assertEquals(bundle, restored)
        assertEquals(activity, RuleMerger.merge(base, restored, emptySet()).effectiveConfig.appRulesByPackage[pkg]?.scopedSplash?.activityName)
    }

    @Test fun rejectsUnknownUnscopedInvalidAndConflictingRules() {
        for (bad in listOf(
            rule.dropLast(1) + ""","action":"tap"}""",
            rule.dropLast(1) + ""","keywords":["跳过"]}""",
            rule.replace(activity, "$pkg.HomeActivity"),
            rule.replace(id, "other.reader:id/splash_skip"),
            rule.replace(id, "$pkg:id/any_button"),
            rule.replace(id, "$id\",\"$id"),
            rule.replace(pkg, "com.android.settings")
        )) assertNull(bad, parse(bad).candidateBundle)
        assertNull(parse(fields = ""","unknown":1""").candidateBundle)
        assertNull(parse("$rule,$rule").candidateBundle)
        val builtin = AppSkipRule(pkg, "built-in", setOf(id))
        val config = base.copy(appRulesByPackage = mapOf(pkg to builtin))
        assertNull(parse(config = config).candidateBundle)
        val bundle = parse().candidateBundle
        assertEquals(builtin, RuleMerger.merge(config, bundle, emptySet()).effectiveConfig.appRulesByPackage[pkg])
    }

    @Test fun scopedMatchingNeverWidensTarget() {
        assertTrue(decision())
        assertTrue(decision(listOf(target.copy(text = " 跳过 3 "), badge)))
        assertFalse(decision(owner = "other.reader"))
        assertFalse(decision(scope = null))
        assertFalse(decision(actual = "$pkg.HomeActivity"))
        assertFalse(decision(window = false))
        assertFalse(decision(version = "2.0"))
        assertFalse(decision(version = null))
        assertFalse(decision(listOf(target.copy(childCount = 1), badge)))
        assertFalse(decision(listOf(target, badge.copy(viewId = null))))
        assertFalse(decision(listOf(target)))
        assertFalse(decision(listOf(target.copy(isClickable = false), badge)))
        assertFalse(decision(listOf(target.copy(text = "跳过登录"), badge)))
        assertFalse(decision(listOf(target.copy(viewId = "$id-other"), badge)))
        assertFalse(decision(listOf(target, badge, target.copy(index = 2))))
        assertFalse(decision(listOf(target, badge, badge.copy(index = 2, text = "确认支付"))))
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
