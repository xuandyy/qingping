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
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercise actual Android widgets and semantic clicks; these fixtures are not third-party app tests. */
@RunWith(AndroidJUnit4::class)
class SplashWidgetTest {
    @Test fun androidWidgetsSkipOnlyTheirOwnButtonInFourAdvertTemplates() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = instrumentation.targetContext
        val matcher = SkipRuleMatcher(SkipRuleConfig.fromJson(ctx.assets.open("skip_rules.json").bufferedReader().use { it.readText() }))
        val activity = instrumentation.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            data class Scene(val badge: String, val skip: String, val prompt: String, val link: String? = null)
            val scenes = listOf(
                Scene("广告", "跳过 5", "摇一摇手机或点击按钮 跳转至详情页或第三方应用"),
                Scene("互动广告 | 已Wi-Fi预加载", "跳过 3", "翻转手机 跳转至修丽可京东自营旗舰店"),
                Scene("互动广告", "跳过 2", "转动手机或点击", "跳转详情页或第三方应用"),
                Scene("推荐广告", "跳过 3", "摇一摇跳转至", "第三方应用或详情页")
            )
            for (scene in scenes) {
                val clicked = CountDownLatch(1)
                instrumentation.runOnMainSync {
                    val frame = FrameLayout(activity)
                    fun label(text: String, gravity: Int, left: Int, top: Int, right: Int, bottom: Int, click: (() -> Unit)? = null) {
                        val v = TextView(activity).apply {
                            this.text = text; textSize = 18f
                            if (click != null) setOnClickListener { click() }
                        }
                        frame.addView(v, FrameLayout.LayoutParams(-2, -2, gravity).apply { setMargins(left, top, right, bottom) })
                    }
                    if (scene.link != null) {
                        if (scene.badge == "推荐广告") {
                            label("反馈", Gravity.LEFT or Gravity.TOP, 20, 110, 0, 0)
                            label(scene.badge, Gravity.LEFT or Gravity.BOTTOM, 15, 0, 0, 25)
                        } else {
                            label("QQ浏览器", Gravity.LEFT or Gravity.TOP, 20, 110, 0, 0)
                            label(scene.badge, Gravity.RIGHT or Gravity.TOP, 0, 110, 250, 0)
                        }
                        label(scene.link, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0, 0, 0, 180)
                    } else {
                        label(scene.badge, Gravity.LEFT or (if (scene.badge == "广告") Gravity.BOTTOM else Gravity.TOP),
                            25, 110, 0, 75)
                    }
                    label(scene.prompt, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0, 0, 0, 280)
                    label(scene.skip, Gravity.TOP or Gravity.RIGHT, 0, 110, 35, 0) { clicked.countDown() }
                    activity.setContentView(frame)
                }
                val automation = instrumentation.uiAutomation
                instrumentation.waitForIdleSync()
                automation.waitForIdle(300, 5000)
                // All synthetic scenes replace the same Activity root; do not read the previous scene's cache.
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) automation.clearCache()
                val root = requireNotNull(automation.rootInActiveWindow)
                assertEquals(ctx.packageName, root.packageName.toString())
                val bounds = Rect().also(root::getBoundsInScreen)
                val snap = AccessibilityNodeMapper.capture(root)
                try {
                    val d = matcher.findMatch("unknown.fixture", "MainActivity", snap.nodes,
                        bounds.right, bounds.bottom, true, false)
                    val fixtureLabels = setOfNotNull(scene.badge, scene.prompt, scene.link, scene.skip)
                    assertTrue("fixture ${scene.badge}/${scene.skip}: $bounds; " +
                        snap.nodes.filter { it.text in fixtureLabels }.map { "${it.text}:${it.isVisibleToUser}:${it.bounds}" },
                        d is MatchDecision.ClickNode)
                    d as MatchDecision.ClickNode
                    assertTrue(d.semanticOnly)
                    assertEquals("开屏广告 · 独立倒计时按钮", d.ruleLabel)
                    assertTrue(snap.rawNodes[d.nodeIndex].performAction(AccessibilityNodeInfo.ACTION_CLICK))
                    assertTrue(clicked.await(2, TimeUnit.SECONDS))
                } finally { snap.recycleLegacyNodes() }
            }
        } finally { instrumentation.runOnMainSync { activity.finish() } }
    }
}
