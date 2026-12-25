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
            version = 2,
            globalSkipKeywords = listOf("跳过", "跳过广告", "关闭广告", "Skip"),
            excludedSkipPhrases = listOf("跳过此步骤", "跳过此项", "跳过当前", "跳过登录", "跳过更新", "不要跳过"),
            jumpDialogHints = listOf("打开外部应用", "即将离开", "是否允许打开", "前往淘宝"),
            jumpDialogSafeTargetHints = listOf("支付宝", "微信", "云闪付", "银行"),
            jumpDialogCancelLabels = listOf("取消", "拒绝", "留在当前应用"),
            defaultSafeBridgePackages = setOf("com.qingping.app", "com.tencent.mm", "com.android.settings"),
            appRulesByPackage = mapOf(
                "com.sina.weibo" to AppSkipRule(
                    packageName = "com.sina.weibo",
                    appName = "微博",
                    viewIds = setOf("com.sina.weibo:id/btn_skip"),
                    keywords = listOf("跳过")
                )
            )
        )
    }

    private fun node(
        index: Int,
        text: String? = null,
        contentDescription: String? = null,
        viewId: String? = null,
        className: String = "android.widget.TextView",
        bounds: UiRect = UiRect(860, 80, 1020, 150),
        clickable: Boolean = true,
        parentIndex: Int = -1
    ) = UiNodeSnapshot(
        index = index,
        viewId = viewId,
        text = text,
        contentDescription = contentDescription,
        className = className,
        bounds = bounds,
        isClickable = clickable,
        isVisibleToUser = true,
        isEnabled = true,
        parentIndex = parentIndex
    )

    @Test
    fun matchesSplashCountdownVariantsAndContentDescription() {
        val matcher = SkipRuleMatcher(testConfig())
        val variants = listOf("跳过", "3s 跳过", "跳过 5s", "跳过广告", "Skip", "Skip 3s", "5秒跳过")
        for (label in variants) {
            val decision = matcher.findMatch(
                packageName = "com.example.news",
                activityName = "SplashActivity",
                nodes = listOf(node(0, text = label), node(1, text = "广告")),
                screenWidth = 1080,
                screenHeight = 2400,
                splashSkipEnabled = true,
                mistapGuardEnabled = true
            )
            assertTrue("Expected match for '$label'", decision is MatchDecision.ClickNode)
            assertEquals(BlockType.SPLASH_SKIP, (decision as MatchDecision.ClickNode).blockType)
        }

        // text 为纯数字倒计时，但 contentDescription 为“跳过广告”也应命中
        val descMatch = matcher.findMatch(
            packageName = "com.example.news",
            activityName = "MainActivity",
            nodes = listOf(node(0, text = "3", contentDescription = "跳过广告")),
            screenWidth = 1080,
            screenHeight = 2400,
            splashSkipEnabled = true,
            mistapGuardEnabled = true,
            withinSplashWindow = true
        )
        assertTrue(descMatch is MatchDecision.ClickNode)
    }

    @Test
    fun prioritizesAppSpecificViewIdOnlyInsideSplashWindowOrSplashActivity() {
        val matcher = SkipRuleMatcher(testConfig())
        val inWindow = matcher.findMatch(
            packageName = "com.sina.weibo",
            activityName = "MainActivity",
            nodes = listOf(node(0, text = "倒计时 4", viewId = "com.sina.weibo:id/btn_skip")),
            screenWidth = 1080,
            screenHeight = 2400,
            splashSkipEnabled = true,
            mistapGuardEnabled = true,
            withinSplashWindow = true
        )
        assertTrue(inWindow is MatchDecision.ClickNode)
        assertTrue((inWindow as MatchDecision.ClickNode).ruleLabel.contains("微博"))

        // 超过开屏窗且不是开屏 Activity 时不再误点普通界面控件
        val outOfWindow = matcher.findMatch(
            packageName = "com.sina.weibo",
            activityName = "FeedMainActivity",
            nodes = listOf(node(0, text = "倒计时 4", viewId = "com.sina.weibo:id/btn_skip")),
            screenWidth = 1080,
            screenHeight = 2400,
            splashSkipEnabled = true,
            mistapGuardEnabled = true,
            withinSplashWindow = false
        )
        assertEquals(MatchDecision.None, outOfWindow)
    }

    @Test
    fun rejectsFalsePositiveTextsEnglishSubstringsAndOversizedOrEditTextNodes() {
        val matcher = SkipRuleMatcher(testConfig())
        val falseCases = listOf(
            node(0, text = "跳过登录"),
            node(0, text = "跳过此步骤"),
            node(0, text = "跳过更新"),
            node(0, text = "Skip 15s"),
            node(0, text = "Skip next"),
            node(0, text = "Skipping"),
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
    fun interceptsAdJumpDialogButExemptsAlipayAndWeChatPay() {
        val matcher = SkipRuleMatcher(testConfig())

        val adJumpNodes = listOf(
            node(0, text = "即将离开当前应用，是否允许打开外部应用“淘宝”？", bounds = UiRect(100, 900, 980, 1050), clickable = false),
            node(1, text = "取消", bounds = UiRect(140, 1120, 480, 1220), clickable = true),
            node(2, text = "允许", bounds = UiRect(540, 1120, 880, 1220), clickable = true)
        )
        val decision = matcher.findMatch(
            packageName = "com.example.reader",
            activityName = "AdActivity",
            nodes = adJumpNodes,
            screenWidth = 1080,
            screenHeight = 2400,
            splashSkipEnabled = true,
            mistapGuardEnabled = true,
            withinMistapDialogWindow = true
        )
        assertTrue(decision is MatchDecision.ClickNode)
        assertEquals(BlockType.DIALOG_CANCEL, (decision as MatchDecision.ClickNode).blockType)

        // 支付宝/微信付款跳转确认窗必须放行，绝不阻断支付
        val alipayJumpNodes = listOf(
            node(0, text = "即将离开当前应用，是否允许打开外部应用“支付宝”完成支付？", bounds = UiRect(100, 900, 980, 1050), clickable = false),
            node(1, text = "取消", bounds = UiRect(140, 1120, 480, 1220), clickable = true),
            node(2, text = "允许", bounds = UiRect(540, 1120, 880, 1220), clickable = true)
        )
        val alipayDecision = matcher.findMatch(
            packageName = "com.sankuai.meituan",
            activityName = "PayActivity",
            nodes = alipayJumpNodes,
            screenWidth = 1080,
            screenHeight = 2400,
            splashSkipEnabled = true,
            mistapGuardEnabled = true,
            withinMistapDialogWindow = true
        )
        assertEquals(MatchDecision.None, alipayDecision)

        // 超过保护窗后也不拦截用户正常发起的外部跳转弹窗
        val outsideWindow = matcher.findMatch(
            packageName = "com.example.reader",
            activityName = "MainActivity",
            nodes = adJumpNodes,
            screenWidth = 1080,
            screenHeight = 2400,
            splashSkipEnabled = true,
            mistapGuardEnabled = true,
            withinSplashWindow = false,
            withinMistapDialogWindow = false
        )
        assertEquals(MatchDecision.None, outsideWindow)
    }

    @Test
    fun mistapJumpGuardHandlesZeroElapsedChineseImeSystemUiAndCooldown() {
        val guard = MisTapJumpGuard(pullbackCooldownMs = 5_000L, splashWindowMs = 7_000L)
        val config = AppConfig(masterEnabled = true, mistapGuardEnabled = true, mistapWindowSeconds = 4)
        val safe = setOf("com.qingping.app", "com.tencent.mm")
        val launchers = setOf("com.android.launcher3")
        val imes = setOf("com.custom.keyboard")

        // 打开应用 A
        assertEquals(
            PullbackDecision.Allow,
            guard.onForegroundPackageChanged("com.news.app", 10_000L, config, safe, launchers, imes)
        )
        assertTrue(guard.isWithinSplashWindow("com.news.app", 15_000L))
        assertFalse(guard.isWithinSplashWindow("com.news.app", 18_500L))

        // 微信输入法 / 百度输入法弹出不应误触发拉回
        assertEquals(
            PullbackDecision.Allow,
            guard.onForegroundPackageChanged("com.tencent.wetype", 10_800L, config, safe, launchers, imes)
        )
        assertEquals(
            PullbackDecision.Allow,
            guard.onForegroundPackageChanged("com.custom.keyboard", 11_000L, config, safe, launchers, imes)
        )

        guard.observeAd("com.news.app", 11_100L, evidence = true)
        // 1.8 秒后突然跳往陌生电商 App B -> 应拉回
        val decision = guard.onForegroundPackageChanged("com.shop.adtarget", 11_800L, config, safe, launchers, imes)
        assertTrue(decision is PullbackDecision.PullBack)
        assertEquals("com.news.app", (decision as PullbackDecision.PullBack).sourcePackage)

        // 同一毫秒（elapsedMs == 0）瞬时跳转也应被捕获
        guard.reset()
        guard.onForegroundPackageChanged("com.news.app", 20_000L, config, safe, launchers, imes)
        guard.observeAd("com.news.app", 20_000L, evidence = true)
        val instantJump = guard.onForegroundPackageChanged("com.shop.adtarget", 20_000L, config, safe, launchers, imes)
        assertTrue(instantJump is PullbackDecision.PullBack)

        // 下拉通知栏（SystemUI 中断）后点通知切换应用，不应误拉回
        guard.reset()
        guard.onForegroundPackageChanged("com.news.app", 30_000L, config, safe, launchers, imes)
        guard.onSystemUiInterrupt()
        val afterNotif = guard.onForegroundPackageChanged("com.shop.adtarget", 31_000L, config, safe, launchers, imes)
        assertEquals(PullbackDecision.Allow, afterNotif)
    }

    @Test
    fun pickingAndReturningWithoutAdEvidenceNeverPullsBack() {
        val guard = MisTapJumpGuard()
        val packages = listOf("chat", "system.media", "chat", "system.docs", "chat")
        for ((i, pkg) in packages.withIndex()) {
            assertEquals(PullbackDecision.Allow, guard.onForegroundPackageChanged(
                pkg, 10_000L + i * 200, AppConfig(), emptySet(), emptySet()))
        }
    }

    @Test
    fun qunarCloseRequiresSpecificPackageAdContextAndActiveWindow() {
        val m = SkipRuleMatcher(testConfig())
        val nodes = listOf(node(0, text = "关闭 2", bounds = UiRect(800, 1600, 980, 1680)),
            node(1, text = "广告"), node(2, text = "点击跳转第三方应用"))
        fun match(pkg: String = "com.Qunar", window: Boolean = true, n: List<UiNodeSnapshot> = nodes) =
            m.findMatch(pkg, "MainActivity", n, 1080, 2400, true, true, window, false)
        assertTrue(match() is MatchDecision.ClickNode)
        assertEquals(MatchDecision.None, match(pkg = "chat"))
        assertEquals(MatchDecision.None, match(window = false))
        assertEquals(MatchDecision.None, match(n = nodes.dropLast(1)))
        assertEquals(MatchDecision.None, match(n = nodes.drop(1)))
    }

    private val topAd = UiRect(24,100,400,173)
    private val topSkip = UiRect(750,100,918,185)
    private val bottomBadge = UiRect(24,1760,105,1810)
    private val bottomCTA = UiRect(106,1450,839,1590)
    private fun generic(n: List<UiNodeSnapshot>, pkg: String = "unlisted.example", active: Boolean = true,
        on: Boolean = true) = SkipRuleMatcher(testConfig()).findMatch(pkg, "MainActivity", n, 946, 2048,
            splashSkipEnabled=on, mistapGuardEnabled=true, withinSplashWindow=active)
    private fun qqShape() = listOf(node(0, text="互动广告 | 已Wi-Fi预加载", bounds=topAd, clickable=false),
        node(1, text="跳过 3", bounds=topSkip), node(2, text="翻转手机 跳转至修丽可京东自营旗舰店", bounds=bottomCTA))
    private fun pinkShape() = listOf(node(0, text="广告", bounds=bottomBadge, clickable=false),
        node(1, contentDescription="跳过 5", bounds=topSkip), node(2, text="摇一摇手机或点击按钮", bounds=bottomCTA),
        node(3, text="跳转至详情页或第三方应用", bounds=UiRect(100,1600,830,1680)))

    @Test fun genericSplashFindsIndependentButtonsForTwoBrowserShapesAndUnlistedPackages() {
        for (pkg in listOf("device.browser", "qq.browser", "unlisted.example")) {
            for (shape in listOf(pinkShape(), qqShape(), pinkShape().take(2) + node(2,
                text="摇一摇手机或点击按钮 跳转至详情页或第三方应用", bounds=bottomCTA))) {
                val result = generic(shape,pkg) as MatchDecision.ClickNode
                assertEquals(1,result.nodeIndex)
                assertTrue(result.semanticOnly)
            }
        }
    }

    @Test fun rotateAdRequiresIndependentBadgeBothInstructionPartsAndRealSkip() {
        val badge = node(0, text="互动广告", bounds=UiRect(590, 105, 720, 160), clickable=false)
        val skip = node(1, text="跳过 2", bounds=topSkip)
        val motion = node(2, text="转动手机或点击", bounds=UiRect(220, 1400, 730, 1500), clickable=false)
        val link = node(3, text="跳转详情页或第三方应用", bounds=UiRect(200, 1510, 753, 1590), clickable=false)
        val split = listOf(badge, skip, motion, link)
        for (scene in listOf(split, listOf(badge, skip, motion.copy(text="转动手机或点击 跳转详情页或第三方应用")),
            split.map { if (it.index == 2) it.copy(text="翻转手机或点击按钮") else it })) {
            val action = generic(scene) as MatchDecision.ClickNode
            assertEquals(1,action.nodeIndex)
            assertTrue(action.semanticOnly)
            assertFalse(SkipRuleMatcher(testConfig()).hasLaunchAdEvidence(scene))
        }
        for (scene in listOf(split.dropLast(1), listOf(badge, skip, link), split.map {
            if (it.index == 0) it.copy(text="广告设置") else it }, split.map {
            if (it.index == 2) it.copy(text="请转动手机或点击重试") else it }, split.map {
            if (it.index == 3) it.copy(text="跳转支付授权页") else it },
            split.map { if (it.index == 3) it.copy(bounds=UiRect(80,195,750,245)) else it },
            split + node(4,text="确认支付",bounds=bottomBadge),
            split.map { if (it.index == 1) it.copy(isClickable=false) else it })) {
            assertEquals(MatchDecision.None, generic(scene))
        }
    }

    @Test fun recommendationBadgeSupportsOrderedSplitAfterJumpVerbButFeedbackIsNotEvidence() {
        val feedback = node(0,text="反馈",bounds=UiRect(48,100,141,185))
        val skip = node(1,text="跳过 3",bounds=topSkip)
        val badge = node(2,text="推荐广告",bounds=UiRect(15,1945,152,2010),clickable=false)
        val first = node(3,text="摇一摇跳转至",bounds=UiRect(275,1190,675,1265),clickable=false)
        val last = node(4,text="第三方应用或详情页",bounds=UiRect(243,1275,692,1350),clickable=false)
        val sample = listOf(feedback,skip,badge,first,last)
        for (good in listOf(sample,sample.take(3)+first.copy(text="摇一摇跳转至 第三方应用或详情页"))) {
            val d = generic(good) as MatchDecision.ClickNode
            assertEquals(skip.index,d.nodeIndex)
            assertTrue(d.semanticOnly)
            assertFalse(SkipRuleMatcher(testConfig()).hasLaunchAdEvidence(good))
        }
        for (bad in listOf(sample.take(2),sample.take(3),sample.take(4),
            sample.map { if(it.index==2) it.copy(text="推荐广告设置") else it },
            sample.map { if(it.index==3) it.copy(text="说明：摇一摇跳转至") else it },
            sample.map { if(it.index==4) it.copy(bounds=UiRect(243,1875,692,1950)) else it },
            sample.map { if(it.index==4) it.copy(bounds=UiRect(243,1100,692,1175)) else it },
            sample.map { if(it.index==1) it.copy(text="反馈") else it },
            sample.map { if(it.index==1) it.copy(text="跳过",isClickable=false) else it })) {
            assertEquals(MatchDecision.None,generic(bad))
        }
    }

    @Test fun genericSplashSupportsSplitBadgeAndCountdownOnlyInOneButton() {
        val button = UiRect(28,100,220,185)
        val parts = listOf(node(0,text="互动广告",bounds=UiRect(420,100,550,175),clickable=false),
            node(1,text="已Wi‑Fi预加载",bounds=UiRect(565,100,812,175),clickable=false),
            node(2,bounds=button),node(3,text="跳过",bounds=UiRect(35,110,140,175),clickable=false,parentIndex=2),
            node(4,text="3",bounds=UiRect(143,110,195,175),clickable=false,parentIndex=2))
        assertEquals(2,(generic(parts) as MatchDecision.ClickNode).nodeIndex)
        assertEquals(MatchDecision.None,generic(parts.take(4) + parts[4].copy(parentIndex=-1)))
        assertEquals(MatchDecision.None,generic(parts + node(5,text="VIP",bounds=UiRect(180,115,213,170),parentIndex=2)))
        assertEquals(MatchDecision.None,generic(parts + node(5,text="立即打开",bounds=button)))
    }

    @Test fun genericSplashAbstainsOnOrdinaryActionsAndUnusableOrAmbiguousTargets() {
        val qq = qqShape()
        for (normal in listOf("允许", "确认支付", "选择图片", "上传文件")) {
            assertEquals(MatchDecision.None,generic(qq + node(3,text=normal,bounds=bottomBadge)))
        }
        for (shape in listOf(qq.take(1), qq + qq[1].copy(index=3,bounds=UiRect(440,110,640,180)),
            qq.map { if (it.index == 1) it.copy(text="Skip 15s") else it },
            qq.map { if (it.index == 1) it.copy(text="跳过登录") else it },
            qq.map { if (it.index == 1) it.copy(isEnabled=false) else it },
            qq.map { if (it.index == 1) it.copy(isClickable=false, parentIndex=-1) else it },
            qq.map { if (it.index == 1) it.copy(bounds=UiRect(0,0,946,2048)) else it },
            listOf(node(0,text="文中提到“互动广告 | 已Wi-Fi预加载”以及跳过 3", bounds=topAd),
                node(1,text="跳过 3",bounds=topSkip)),
            listOf(node(0,text="是否允许打开相册？"),node(1,text="取消"),node(2,text="跳过")))) {
            assertEquals(MatchDecision.None,generic(shape))
        }
        assertEquals(MatchDecision.None,generic(qq,active=false))
        assertEquals(MatchDecision.None,generic(qq,on=false))
        assertFalse(SkipRuleMatcher(testConfig()).hasLaunchAdEvidence(qq))
        val refused = generic(qq) as MatchDecision.ClickNode
        assertFalse(refused.executeClick({ false },{ error("no gesture fallback") },{ error("no statistics") }))
    }

    private fun youdao(nodes: List<UiNodeSnapshot>, pkg: String = "com.youdao.dict", inside: Boolean = true,
        enabled: Boolean = true, activity: String = "MainActivity") = SkipRuleMatcher(testConfig()).findMatch(
        pkg, activity, nodes, 1080, 2400, enabled, true, inside, inside)

    @Test
    fun youdaoUsesSeparateTopCountdownNotScreenXOrSharedParent() {
        for (x in listOf(320, 590, 650)) {
            val button = node(0, bounds = UiRect(x, 100, x + 188, 175))
            val label = node(1, contentDescription = "跳过 3", bounds = UiRect(x+10, 110, x+155, 165),
                clickable = false, parentIndex = 0)
            val vip = node(2, text = "VIP 去广告", bounds = UiRect(x+200, 100, x+415, 175))
            assertEquals(MatchDecision.ClickNode(0, button.bounds, BlockType.SPLASH_SKIP, "有道词典 · 开屏跳过倒计时", semanticOnly = true),
                youdao(listOf(button, label, vip)))
            val direct = label.copy(isClickable = true)
            assertEquals(1, (youdao(listOf(button, direct, vip)) as MatchDecision.ClickNode).nodeIndex)
        }
    }

    @Test
    fun youdaoRejectsVipAloneMergedOverlappingAndUnsafeContexts() {
        val skip = node(0, text = "跳过 3", bounds = UiRect(590, 100, 785, 175))
        val vip = node(1, text = "VIP去广告", bounds = UiRect(800, 100, 1000, 175))
        val pair = listOf(skip, vip)
        assertEquals(MatchDecision.None, youdao(pair, pkg = "chat"))
        assertEquals(MatchDecision.None, youdao(pair, inside = false, activity = "AdActivity"))
        assertEquals(MatchDecision.None, youdao(pair, enabled = false))
        for (bad in listOf(listOf(vip.copy(index=0)), listOf(skip),
            listOf(skip.copy(contentDescription="VIP去广告"), vip),
            listOf(skip.copy(text="跳过 3 VIP去广告")),
            listOf(skip.copy(text="跳过此步骤"), vip),
            listOf(skip.copy(isEnabled=false), vip),
            listOf(skip, vip.copy(isVisibleToUser=false)),
            listOf(skip, vip.copy(bounds=UiRect(700, 100, 1000, 175))),
            listOf(skip, vip.copy(bounds=UiRect(800, 300, 1000, 375))),
            listOf(skip.copy(bounds=UiRect(590, 1100, 785, 1175)), vip.copy(bounds=UiRect(800, 1100, 1000, 1175))),
            listOf(skip.copy(isClickable=false, parentIndex=2), vip.copy(parentIndex=2),
                node(2, bounds=UiRect(585, 95, 1005, 180))))) {
            assertEquals(MatchDecision.None, youdao(bad))
        }
    }

    @Test
    fun rejectedOrInvalidatedSemanticClickNeverUsesOldCoordinatesOrCounts() {
        val nodes = listOf(node(0, text = "跳过 3", bounds = UiRect(590, 100, 785, 175)),
            node(1, text = "VIP去广告", bounds = UiRect(800, 100, 1000, 175)))
        val d = youdao(nodes) as MatchDecision.ClickNode
        var count = 0
        assertFalse(d.executeClick({ false }, { error("unexpected fallback") }, { count++ }))
        assertEquals(0, count)
        assertTrue(d.executeClick({ true }, { error("unexpected fallback") }, { count++ }))
        assertEquals(1, count)
        assertTrue(d.copy(semanticOnly = false).executeClick({ error("legacy path") }, { true },
            { error("legacy callback is owned by the legacy action") }))
    }

    @Test
    fun legacyMarkedSingleSkipStillWorksWithoutYoudaoVip() {
        val single = node(0, text = "跳过 3")
        val marked = listOf(single, node(1, text = "广告"))
        for (pkg in listOf("com.youdao.dict", "com.example.news"))
            assertEquals(0, (youdao(marked, pkg) as MatchDecision.ClickNode).nodeIndex)
    }

    @Test
    fun genericUploadSheetNotCancelledAndPermissionIsNotLiveness() {
        val m = SkipRuleMatcher(testConfig())
        val nodes = listOf(node(0, text = "是否允许打开相册？"), node(1, text = "取消"))
        assertEquals(MatchDecision.None, m.findMatch("chat", "ChatActivity", nodes, 1080, 2400, true, true))
        val permitted = com.qingping.app.model.KeepAliveStatus(accessibilityEnabled = true,
            notificationAllowed = true, keepAliveNotificationEnabled = true)
        assertFalse(permitted.accessibilityReady)
        assertFalse(permitted.notificationReady)
        assertTrue(permitted.copy(accessibilityServiceAlive = true).accessibilityReady)
        assertTrue(permitted.copy(foregroundServiceRunning = true).notificationReady)
    }

    @Test
    fun normalUploadDownloadSkipAndUserLinksAreNotAds() {
        val matcher = SkipRuleMatcher(testConfig())
        for (cls in listOf("UploadActivity", "DownloadActivity", "WelcomeActivity", "SplashActivity")) {
            for (inside in listOf(true, false)) {
                assertEquals(MatchDecision.None, matcher.findMatch("chat", cls,
                    listOf(node(0, text = "Skip")), 1080, 2400, true, true, inside, inside))
                assertEquals(MatchDecision.None, matcher.findMatch("chat", cls,
                    listOf(node(0, text = "前往淘宝"), node(1, text = "取消")), 1080, 2400, true, true, inside, inside))
            }
        }
        val labels = listOf(node(0, text = "业务秘密", contentDescription = "取消"),
            node(1, text = "是否允许打开外部应用"))
        val d = matcher.findMatch("reader", "AdActivity", labels, 1080, 2400, true, true)
        assertEquals("广告跳转确认窗取消", (d as MatchDecision.ClickNode).ruleLabel)
    }

    @Test
    fun cancelledAndDuplicateGestureCompletionsNeverCount() {
        var writes = 0
        val cancelled = ActionCompletion { writes++ }
        cancelled.finish(false); cancelled.finish(true)
        assertEquals(0, writes)
        val complete = ActionCompletion { writes++ }
        complete.finish(true); complete.finish(true)
        assertEquals(1, writes)
    }

    @Test
    fun cooldownTrackerPreventsRapidDuplicateClicks() {
        val tracker = CooldownTracker(defaultCooldownMs = 1_500L)
        assertTrue(tracker.canTrigger("pkg:skip", 1_000L))
        tracker.record("pkg:skip", 1_000L)
        assertFalse(tracker.canTrigger("pkg:skip", 2_000L))
        assertTrue(tracker.canTrigger("pkg:skip", 2_600L))
    }

    @Test
    fun youdaoBottomRightSkipMatchesSafelyWithoutTouchingTopVip() {
        val matcher = SkipRuleMatcher(testConfig())
        val vip = node(0, text = "VIP去广告>", bounds = UiRect(790, 100, 1030, 175))
        val swipe = node(1, text = "向上滑动", bounds = UiRect(410, 1740, 670, 1810), clickable = false)
        val dest = node(2, text = "前往详情页面或第三方应用", bounds = UiRect(210, 1820, 870, 1890), clickable = false)
        val footer = node(3, text = "网易有道词典", bounds = UiRect(360, 2120, 720, 2200), clickable = false)
        val bottomSkip = node(4, text = "3 跳过", bounds = UiRect(830, 2110, 1020, 2190))

        val decision = youdao(listOf(vip, swipe, dest, footer, bottomSkip)) as MatchDecision.ClickNode
        assertEquals(4, decision.nodeIndex)
        assertTrue(decision.semanticOnly)
        assertTrue(matcher.hasLaunchAdEvidence(listOf(vip, swipe, dest, footer, bottomSkip)))

        // VIP alone at top (self-drawn bottom-right skip not in a11y) -> Layer 1 abstains, Layer 2 OCR allowed!
        val hybridNodes = listOf(vip, swipe, dest, footer)
        assertEquals(MatchDecision.None, youdao(hybridNodes))
        assertFalse(matcher.isSplashTemplateSafetyVetoed("com.youdao.dict", hybridNodes, 1080, 2400))

        // Shared clickable parent with VIP -> strictly rejected and safety-vetoed
        val sharedRoot = node(2, bounds = UiRect(0, 0, 1080, 2400), clickable = true)
        val sharedNodes = listOf(
            vip.copy(index = 0, parentIndex = 2),
            bottomSkip.copy(index = 1, isClickable = false, parentIndex = 2),
            sharedRoot
        )
        assertEquals(MatchDecision.None, youdao(sharedNodes))
        assertTrue(matcher.isSplashTemplateSafetyVetoed("com.youdao.dict", sharedNodes, 1080, 2400))
    }

    @Test
    fun bilibiliSwipeUpPromoAndMalaysiaShakeBottomRightSkipsMatch() {
        val matcher = SkipRuleMatcher(testConfig())

        // Ad B: Bilibili lower-center "向上滑动" + "上B站看跨年晚会", bottom-right "跳过 5"
        val biliNodes = listOf(
            node(0, text = "向上滑动", bounds = UiRect(410, 1740, 670, 1810), clickable = false),
            node(1, text = "上B站看跨年晚会", bounds = UiRect(280, 1825, 800, 1895), clickable = false),
            node(2, text = "bilibili", bounds = UiRect(48, 2120, 260, 2200), clickable = false),
            node(3, text = "跳过 5", bounds = UiRect(840, 2120, 1025, 2200))
        )
        val biliDecision = matcher.findMatch(
            "tv.danmaku.bili", "MainActivity", biliNodes, 1080, 2400, true, true, true, true
        ) as MatchDecision.ClickNode
        assertEquals(3, biliDecision.nodeIndex)
        assertTrue(biliDecision.semanticOnly)

        // Normal app tab bar vetoes standalone swipe-up
        val biliWithTabs = biliNodes + listOf(
            node(4, text = "首页", bounds = UiRect(40, 2240, 180, 2340)),
            node(5, text = "我的", bounds = UiRect(880, 2240, 1020, 2340))
        )
        assertEquals(
            MatchDecision.None,
            matcher.findMatch("tv.danmaku.bili", "MainActivity", biliWithTabs, 1080, 2400, true, true, true, true)
        )

        // Ad C: Malaysia Airlines top-right "VIP去广告>", "摇动手机" + "前往详情页面或第三方应用", bottom-right "2 跳过"
        val malaysiaNodes = listOf(
            node(0, text = "VIP去广告>", bounds = UiRect(790, 100, 1030, 175)),
            node(1, text = "摇动手机", bounds = UiRect(410, 1720, 670, 1790), clickable = false),
            node(2, text = "前往详情页面或第三方应用", bounds = UiRect(200, 1805, 880, 1875), clickable = false),
            node(3, text = "2 跳过", bounds = UiRect(840, 2110, 1025, 2190))
        )
        val malaysiaDecision = matcher.findMatch(
            "com.example.travel", "MainActivity", malaysiaNodes, 1080, 2400, true, true, true, true
        ) as MatchDecision.ClickNode
        assertEquals(3, malaysiaDecision.nodeIndex)
        assertTrue(malaysiaDecision.semanticOnly)
        assertTrue(matcher.hasLaunchAdEvidence(malaysiaNodes))
    }

    @Test
    fun selfPromoSplashCountdownMatchesWhileNormalAppTabsAndPlainSkipReject() {
        val matcher = SkipRuleMatcher(testConfig())

        // Ad D: China Telecom top-right "分享", lower-center "立即参与", bottom-right "跳过 2s"
        val telecomNodes = listOf(
            node(0, text = "分享", bounds = UiRect(900, 100, 1020, 170)),
            node(1, text = "光耀网龄", bounds = UiRect(340, 600, 740, 720), clickable = false),
            node(2, text = "立即参与", bounds = UiRect(310, 1820, 770, 1930)),
            node(3, text = "跳过 2s", bounds = UiRect(830, 2120, 1025, 2200))
        )
        val telecomDecision = matcher.findMatch(
            "com.ct.client", "MainActivity", telecomNodes, 1080, 2400, true, true, true, true
        ) as MatchDecision.ClickNode
        assertEquals(3, telecomDecision.nodeIndex)
        assertEquals(BlockType.SPLASH_SKIP, telecomDecision.blockType)

        // Outside splash window -> rejected
        assertEquals(
            MatchDecision.None,
            matcher.findMatch("com.ct.client", "MainActivity", telecomNodes, 1080, 2400, true, true, false, false)
        )

        // Plain "跳过" without countdown + "立即参与" -> rejected
        val plainSkipNodes = telecomNodes.map { if (it.index == 3) it.copy(text = "跳过") else it }
        assertEquals(
            MatchDecision.None,
            matcher.findMatch("com.ct.client", "MainActivity", plainSkipNodes, 1080, 2400, true, true, true, true)
        )

        // Normal app page with "立即参与" + bottom tab bar ("首页"/"消息"/"我的") -> rejected
        val normalAppTabs = telecomNodes + listOf(
            node(4, text = "首页", bounds = UiRect(40, 2250, 180, 2340)),
            node(5, text = "消息", bounds = UiRect(440, 2250, 580, 2340)),
            node(6, text = "我的", bounds = UiRect(860, 2250, 1000, 2340))
        )
        assertEquals(
            MatchDecision.None,
            matcher.findMatch("com.ct.client", "MainActivity", normalAppTabs, 1080, 2400, true, true, true, true)
        )

        // Protected UI present -> rejected
        val protectedNodes = telecomNodes + node(4, text = "确认支付", bounds = UiRect(300, 1400, 780, 1500))
        assertEquals(
            MatchDecision.None,
            matcher.findMatch("com.ct.client", "MainActivity", protectedNodes, 1080, 2400, true, true, true, true)
        )
    }

    @Test
    fun recognizesPluralAdActivitiesAndTwistSplashCue() {
        val matcher = SkipRuleMatcher(testConfig())
        for (cls in listOf("com.cainiao.wireless.AdsActivity", "SplashAdsActivity", "AdsSplashActivity", "AdvertsActivity")) {
            assertTrue("Expected $cls to be recognized as ad activity", matcher.isAdActivity(cls))
        }
        assertFalse(matcher.isAdActivity("WelcomeActivity"))

        // Cainiao-style twist splash ad in Layer 1
        val twistNodes = listOf(
            node(0, text = "跳过", bounds = UiRect(910, 120, 1030, 210)),
            node(1, text = "扭一扭或点击了解更多", bounds = UiRect(240, 1740, 840, 1840), clickable = false),
            node(2, text = "广告", bounds = UiRect(48, 1940, 150, 1990), clickable = false)
        )
        assertTrue(matcher.hasLaunchAdEvidence(twistNodes))
        assertFalse(matcher.isSplashTemplateSafetyVetoed("com.cainiao.wireless", twistNodes, 1080, 2400))
        val decision = matcher.findMatch(
            packageName = "com.cainiao.wireless",
            activityName = "com.cainiao.wireless.AdsActivity",
            nodes = twistNodes,
            screenWidth = 1080,
            screenHeight = 2400,
            splashSkipEnabled = true,
            mistapGuardEnabled = true,
            withinSplashWindow = true
        )
        assertTrue("Expected Layer 1 click on AdsActivity skip button, got $decision", decision is MatchDecision.ClickNode)
    }
}
