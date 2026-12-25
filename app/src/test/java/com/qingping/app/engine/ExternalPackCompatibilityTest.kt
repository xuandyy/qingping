package com.qingping.app.engine

import com.qingping.app.engine.rules.ExternalRuleParserAndValidator
import com.qingping.app.engine.rules.RuleMerger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What dropping foreign predicates would actually do in the v1 importer + matcher. */
class ExternalPackCompatibilityTest {
    private val pkg = "example.reader"
    private val id = "$pkg:id/splash_ad_skip"
    private val base = SkipRuleConfig(
        globalSkipKeywords = emptyList(), excludedSkipPhrases = listOf("跳过登录"),
        jumpDialogHints = emptyList(), jumpDialogSafeTargetHints = emptyList(),
        jumpDialogCancelLabels = emptyList(), defaultSafeBridgePackages = emptySet(),
        appRulesByPackage = emptyMap()
    )

    private fun matcher(additionalFields: String = ""): SkipRuleMatcher {
        val raw = """{"schemaVersion":1,"appRules":[{"packageName":"$pkg","viewIds":["$id"]$additionalFields}]}"""
        val preview = ExternalRuleParserAndValidator.parseAndValidate(raw, base)
        assertEquals(1, preview.acceptedCount)
        assertTrue(preview.rejectedEntries.isEmpty())
        return SkipRuleMatcher(RuleMerger.merge(base, preview.candidateBundle, emptySet()).effectiveConfig)
    }

    private val target = UiNodeSnapshot(
        index = 0, viewId = id, text = null, contentDescription = null, className = null,
        bounds = UiRect(850, 60, 1010, 150), isClickable = true, isVisibleToUser = true,
        isEnabled = true, parentIndex = -1
    )

    private fun runMatch(m: SkipRuleMatcher, owner: String = pkg, activity: String = "example.Home",
                         window: Boolean = true, nodes: List<UiNodeSnapshot> = listOf(target)) =
        m.findMatch(owner, activity, nodes, 1080, 2400, splashSkipEnabled = true,
            mistapGuardEnabled = false, withinSplashWindow = window)

    @Test fun exactIdWorksOnlyForQualifiedNodesInItsPackage() {
        val m = matcher()
        assertTrue(runMatch(m) is MatchDecision.ClickNode)
        assertEquals(MatchDecision.None, runMatch(m, owner = "example.other"))
        for (node in listOf(target.copy(viewId = id + "_other"), target.copy(isEnabled = false),
            target.copy(isVisibleToUser = false), target.copy(text = "跳过登录"))) {
            assertEquals(MatchDecision.None, runMatch(m, nodes = listOf(node)))
        }
    }

    @Test fun foreignActivityAndTimeFieldsDoNotConfineAnImportedId() {
        // A syntactically successful preview does not guarantee semantic compatibility.
        val m = matcher(""","activityIds":["example.OnlyHere"],"matchTime":1""")
        assertTrue(runMatch(m, activity = "example.Different") is MatchDecision.ClickNode)
        assertEquals(MatchDecision.None, runMatch(m, window = false))
        assertTrue(runMatch(m, activity = "example.AdActivity", window = false) is MatchDecision.ClickNode)
    }

    @Test fun nodeIdDoesNotRequireTheMatchedChildItselfToBeClickable() {
        val parent = target.copy(viewId = null)
        val child = target.copy(index = 1, isClickable = false, parentIndex = 0)
        val result = runMatch(matcher(), nodes = listOf(parent, child))
        assertTrue(result is MatchDecision.ClickNode)
        assertEquals(parent.index, (result as MatchDecision.ClickNode).nodeIndex)
    }
}
