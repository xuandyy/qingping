package com.qingping.app.engine

import com.qingping.app.model.AppConfig
import com.qingping.app.model.BlockType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QingPingEngineTest {

    private fun testConfig(): SkipRuleConfig {
        return SkipRuleConfig(
            version = 1,
            globalSkipKeywords = listOf("跳过", "跳过广告", "关闭广告", "Skip"),
            excludedSkipPhrases = listOf("跳过此步骤", "跳过登录", "跳过更新", "不要跳过"),
            jumpDialogHints = listOf("打开外部应用", "即将离开", "是否允许打开", "前往淘宝"),
            jumpDialogCancelLabels = listOf("取消", "拒绝", "留在当前应用"),
            defaultSafeBridgePackages = setOf("com.qingping.app", "com.tencent.mm", "com.android.settings"),
            appRulesByPackage = mapOf(
                "com.sina.weibo" to AppSkipRule(
                    packageName = "com.sina.weibo",
                    appName = "微博",
                    viewIds = listOf("com.sina.weibo:id/btn_skip"),
                    keywords = listOf("跳过")
                )
            )
        )
    }

    private fun node(
        index: Int,
        text: String? = null,
        viewId: String? = null,
        className: String = "android.widget.TextView",
        bounds: UiRect = UiRect(860, 80, 1020, 150),
        clickable: Boolean = true,
        parentIndex: Int = -1
    ) = UiNodeSnapshot(
        index = index,
        viewId = viewId,
        text = text,
        contentDescription = null,
        className = className,
        bounds = bounds,
        isClickable = clickable,
        isVisibleToUser = true,
        isEnabled = true,
        parentIndex = parentIndex
    )

    @Test
    fun matchesSplashCountdownVariants() {
        val matcher = SkipRuleMatcher(testConfig())
        val variants = listOf("跳过", "3s 跳过", "跳过 5s", "跳过广告", "Skip 3s", "5秒跳过")
        for (label in variants) {
            val decision = matcher.findMatch(
                packageName = "com.example.news",
                activityName = "SplashActivity",
                nodes = listOf(node(0, text = label)),
                screenWidth = 1080,
                screenHeight = 2400,
                splashSkipEnabled = true,
                mistapGuardEnabled = true
            )
            assertTrue("Expected match for '$label'", decision is MatchDecision.ClickNode)
            assertEquals(BlockType.SPLASH_SKIP, (decision as MatchDecision.ClickNode).blockType)
        }
    }

    @Test
    fun prioritizesAppSpecificViewId() {
        val matcher = SkipRuleMatcher(testConfig())
        val decision = matcher.findMatch(
            packageName = "com.sina.weibo",
            activityName = "SplashActivity",
            nodes = listOf(
                node(0, text = "倒计时 4", viewId = "com.sina.weibo:id/btn_skip")
            ),
            screenWidth = 1080,
            screenHeight = 2400,
            splashSkipEnabled = true,
            mistapGuardEnabled = true
        )
        assertTrue(decision is MatchDecision.ClickNode)
        val click = decision as MatchDecision.ClickNode
        assertEquals(BlockType.SPLASH_SKIP, click.blockType)
        assertTrue(click.ruleLabel.contains("微博"))
    }

    @Test
    fun rejectsFalsePositiveTextsAndOversizedOrEditTextNodes() {
        val matcher = SkipRuleMatcher(testConfig())
        val falseCases = listOf(
            node(0, text = "跳过登录"),
            node(0, text = "跳过此步骤"),
            node(0, text = "跳过更新"),
            node(0, text = "跳过", className = "android.widget.EditText"),
            node(0, text = "跳过", bounds = UiRect(0, 100, 950, 900))
        )
        for (candidate in falseCases) {
            val decision = matcher.findMatch(
                packageName = "com.example.app",
                activityName = "MainActivity",
                nodes = listOf(candidate),
                screenWidth = 1080,
                screenHeight = 2400,
                splashSkipEnabled = true,
                mistapGuardEnabled = true
            )
            assertEquals("Should reject ${candidate.text}/${candidate.className}", MatchDecision.None, decision)
        }
    }

    @Test
    fun interceptsExternalJumpConfirmationDialog() {
        val matcher = SkipRuleMatcher(testConfig())
        val nodes = listOf(
            node(0, text = "即将离开当前应用，是否允许打开外部应用“淘宝”？", bounds = UiRect(100, 900, 980, 1050), clickable = false),
            node(1, text = "取消", bounds = UiRect(140, 1120, 480, 1220), clickable = true),
            node(2, text = "允许", bounds = UiRect(540, 1120, 880, 1220), clickable = true)
        )
        val decision = matcher.findMatch(
            packageName = "com.example.reader",
            activityName = "AdActivity",
            nodes = nodes,
            screenWidth = 1080,
            screenHeight = 2400,
            splashSkipEnabled = true,
            mistapGuardEnabled = true
        )
        assertTrue(decision is MatchDecision.ClickNode)
        val click = decision as MatchDecision.ClickNode
        assertEquals(BlockType.DIALOG_CANCEL, click.blockType)
        assertEquals(1, click.nodeIndex)
    }

    @Test
    fun mistapJumpGuardPullsBackWithinProtectionWindowAndRespectsSafetyRules() {
        val guard = MisTapJumpGuard(pullbackCooldownMs = 5_000L)
        val config = AppConfig(masterEnabled = true, mistapGuardEnabled = true, mistapWindowSeconds = 4)
        val safe = setOf("com.qingping.app", "com.tencent.mm")
        val launchers = setOf("com.android.launcher3")

        // 打开应用 A
        assertEquals(
            PullbackDecision.Allow,
            guard.onForegroundPackageChanged("com.news.app", 10_000L, config, safe, launchers)
        )
        // 1.8 秒后突然跳往陌生电商 App B -> 应拉回
        val decision = guard.onForegroundPackageChanged("com.shop.adtarget", 11_800L, config, safe, launchers)
        assertTrue(decision is PullbackDecision.PullBack)
        assertEquals("com.news.app", (decision as PullbackDecision.PullBack).sourcePackage)
        assertEquals("com.shop.adtarget", decision.targetPackage)

        // 冷却期内不再反复拉回
        assertEquals(
            PullbackDecision.Allow,
            guard.onForegroundPackageChanged("com.shop.adtarget2", 13_000L, config, safe, launchers)
        )

        // 回到桌面后重新打开应用，超过 4 秒后正常切换其他 App -> 放行
        guard.onForegroundPackageChanged("com.android.launcher3", 20_000L, config, safe, launchers)
        guard.onForegroundPackageChanged("com.news.app", 21_000L, config, safe, launchers)
        assertEquals(
            PullbackDecision.Allow,
            guard.onForegroundPackageChanged("com.shop.adtarget", 26_500L, config, safe, launchers)
        )

        // 微信等安全中转应用切去淘宝 -> 放行
        guard.onForegroundPackageChanged("com.android.launcher3", 30_000L, config, safe, launchers)
        guard.onForegroundPackageChanged("com.tencent.mm", 31_000L, config, safe, launchers)
        assertEquals(
            PullbackDecision.Allow,
            guard.onForegroundPackageChanged("com.shop.adtarget", 32_000L, config, safe, launchers)
        )
    }

    @Test
    fun cooldownTrackerPreventsRapidDuplicateClicks() {
        val tracker = CooldownTracker(defaultCooldownMs = 1_500L)
        assertTrue(tracker.canTrigger("pkg:skip", 1_000L))
        tracker.record("pkg:skip", 1_000L)
        assertFalse(tracker.canTrigger("pkg:skip", 2_000L))
        assertTrue(tracker.canTrigger("pkg:skip", 2_600L))
    }
}
