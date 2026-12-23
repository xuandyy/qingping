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
    @Test fun androidWidgetsSkipOnlyTheirOwnButtonInTwoAdvertTemplates() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = instrumentation.targetContext
        val matcher = SkipRuleMatcher(SkipRuleConfig.fromJson(ctx.assets.open("skip_rules.json").bufferedReader().use { it.readText() }))
        val activity = instrumentation.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            for (interactive in listOf(false, true)) {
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
                    label(if (interactive) "互动广告 | 已Wi-Fi预加载" else "广告",
                        Gravity.LEFT or (if (interactive) Gravity.TOP else Gravity.BOTTOM), 25, 110, 0, 75)
                    label(if (interactive) "翻转手机 跳转至修丽可京东自营旗舰店" else "摇一摇手机或点击按钮 跳转至详情页或第三方应用",
                        Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0, 0, 0, 280)
                    label(if (interactive) "跳过 3" else "跳过 5", Gravity.TOP or Gravity.RIGHT, 0, 110, 35, 0) { clicked.countDown() }
                    activity.setContentView(frame)
                }
                val automation = instrumentation.uiAutomation
                automation.waitForIdle(300, 5000)
                val root = requireNotNull(automation.rootInActiveWindow)
                assertEquals(ctx.packageName, root.packageName.toString())
                val bounds = Rect().also(root::getBoundsInScreen)
                val snap = AccessibilityNodeMapper.capture(root)
                try {
                    val d = matcher.findMatch("unknown.fixture", "MainActivity", snap.nodes,
                        bounds.right, bounds.bottom, true, false) as MatchDecision.ClickNode
                    assertTrue(d.semanticOnly)
                    assertEquals("开屏广告 · 独立倒计时按钮", d.ruleLabel)
                    assertTrue(snap.rawNodes[d.nodeIndex].performAction(AccessibilityNodeInfo.ACTION_CLICK))
                    assertTrue(clicked.await(2, TimeUnit.SECONDS))
                } finally { snap.recycleLegacyNodes() }
            }
        } finally { instrumentation.runOnMainSync { activity.finish() } }
    }
}
