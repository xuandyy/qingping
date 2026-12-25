package com.qingping.app.engine

import android.content.Intent
import android.graphics.Rect
import android.view.Gravity
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qingping.app.MainActivity
import com.qingping.app.data.RuleGovernanceStore
import com.qingping.app.engine.rules.ExternalRuleParserAndValidator
import com.qingping.app.engine.rules.RuleMerger
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Isolated test data and Android widgets only; never accesses another installed app. */
@RunWith(AndroidJUnit4::class)
class ScopedRuleInstrumentedTest {
    @Test fun storedImportMatchesOnlyScopedSelfClickableAndroidWidget() {
        val instr = InstrumentationRegistry.getInstrumentation()
        val context = instr.targetContext
        val pkg = "fixture.reader"
        val page = "$pkg.SplashActivity"
        val id = "$pkg:id/splash_skip"
        val evidence = "$pkg:id/ad_image"
        val base = SkipRuleConfig.fromJson(context.assets.open("skip_rules.json").bufferedReader().use { it.readText() })
        val config = base.copy(globalSkipKeywords = emptyList(), appRulesByPackage = emptyMap())
        val raw = """{"schemaVersion":2,"appRules":[{"packageName":"$pkg","appName":"Fixture","viewIds":["$id"],
            "scope":{"activityName":"$page","versionName":"1.0","evidenceViewId":"$evidence"}}]}"""
        val preview = ExternalRuleParserAndValidator.parseAndValidate(raw, config)
        assertEquals(1, preview.acceptedCount)
        val dir = Files.createTempDirectory(context.cacheDir.toPath(), "scoped-test").toFile()
        val store = RuleGovernanceStore(dir)
        val activity = instr.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            assertTrue(store.saveExternalBundle(requireNotNull(preview.candidateBundle)))
            val restored = requireNotNull(store.loadExternalBundle())
            assertEquals(page, restored.rules.single().scopedSplash?.activityName)
            assertNull(ExternalRuleParserAndValidator.parseAndValidate(raw.replace("\"versionName\":\"1.0\"", "\"unknown\":true"), config).candidateBundle)
            val matcher = SkipRuleMatcher(RuleMerger.merge(config, restored, emptySet()).effectiveConfig)
            val clicked = CountDownLatch(1)
            instr.runOnMainSync {
                val frame = FrameLayout(activity)
                val skip = TextView(activity).apply {
                    text = "跳过"; textSize = 18f; setOnClickListener { clicked.countDown() }
                }
                val advert = TextView(activity).apply { text = "广告"; textSize = 18f }
                frame.addView(skip, FrameLayout.LayoutParams(180, 95, Gravity.TOP or Gravity.RIGHT).apply { setMargins(0, 110, 35, 0) })
                frame.addView(advert, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
                activity.setContentView(frame)
            }
            instr.waitForIdleSync()
            val automation = instr.uiAutomation
            automation.waitForIdle(300, 5000)
            if (android.os.Build.VERSION.SDK_INT >= 34) automation.clearCache()
            val root = requireNotNull(automation.rootInActiveWindow)
            assertEquals(context.packageName, root.packageName.toString())
            val bounds = Rect().also(root::getBoundsInScreen)
            val snap = AccessibilityNodeMapper.capture(root)
            try {
                // Resource IDs are synthetic; node class, child count, text, visibility and clickability are real.
                val nodes = snap.nodes.map { node ->
                    when (node.text) {
                        "跳过" -> node.copy(viewId = id)
                        "广告" -> node.copy(viewId = evidence)
                        else -> node
                    }
                }
                fun scoped(scope: String?, version: String?, inputs: List<UiNodeSnapshot> = nodes) =
                    (matcher.findMatch(pkg, page, inputs, bounds.right, bounds.bottom, true, false,
                        scopedLaunchActivity = scope, scopedAppVersion = version) as? MatchDecision.ClickNode)?.takeIf { it.scopedRule }
                assertNull(scoped(null, "1.0"))
                assertNull(scoped(page, "2.0"))
                assertNull(scoped(page, "1.0", nodes.map { if (it.viewId == evidence) it.copy(viewId = null) else it }))
                assertEquals(1L, clicked.count)
                val matched = requireNotNull(scoped(page, "1.0"))
                assertTrue(matched.semanticOnly)
                assertEquals(id, nodes[matched.nodeIndex].viewId)
                assertTrue(snap.rawNodes[matched.nodeIndex].performAction(AccessibilityNodeInfo.ACTION_CLICK))
                assertTrue(clicked.await(3, TimeUnit.SECONDS))
            } finally {
                snap.recycleLegacyNodes()
            }
        } finally {
            instr.runOnMainSync { activity.finish() }
            dir.deleteRecursively()
        }
    }
}
