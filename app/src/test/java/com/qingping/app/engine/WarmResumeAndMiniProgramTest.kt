package com.qingping.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WarmResumeAndMiniProgramTest {

    private val tracker = WarmResumeAndMiniProgramTracker(
        warmResumeWindowMs = 5_000L,
        minInterruptGapMs = 1_500L,
        miniProgramWindowMs = 7_000L
    )

    @Test
    fun systemUiInterruptMeetingMinGapTriggersWarmResumeWindow() {
        val pkg = "com.example.news"
        assertEquals(
            SessionTrigger.NONE,
            tracker.onForegroundChanged(pkg, "MainActivity", 1_000L, warmResumeEnabled = true, miniProgramEnabled = true)
        )

        tracker.onSystemUiInterrupt(5_000L)
        // Repeated SystemUI interrupt should not reset initial interrupt timestamp.
        tracker.onSystemUiInterrupt(6_000L)

        val trigger = tracker.onForegroundChanged(
            packageName = pkg,
            activityName = "MainActivity",
            nowMs = 6_600L,
            warmResumeEnabled = true,
            miniProgramEnabled = true
        )
        assertEquals(SessionTrigger.WARM_RESUME, trigger)
        assertTrue(tracker.isWithinWarmResumeWindow(pkg, 6_600L))
        assertTrue(tracker.isWithinWarmResumeWindow(pkg, 11_600L))
        assertFalse(tracker.isWithinWarmResumeWindow(pkg, 11_601L))
        assertFalse(tracker.isWithinWarmResumeWindow("com.other.app", 7_000L))
    }

    @Test
    fun briefSystemUiInterruptBelowMinGapDoesNotTriggerWarmResume() {
        val pkg = "com.example.news"
        tracker.onForegroundChanged(pkg, "MainActivity", 1_000L, warmResumeEnabled = true, miniProgramEnabled = true)

        tracker.onSystemUiInterrupt(5_000L)
        val trigger = tracker.onForegroundChanged(
            packageName = pkg,
            activityName = "MainActivity",
            nowMs = 6_200L,
            warmResumeEnabled = true,
            miniProgramEnabled = true
        )
        assertEquals(SessionTrigger.NONE, trigger)
        assertFalse(tracker.isWithinWarmResumeWindow(pkg, 6_200L))
    }

    @Test
    fun screenOffAndUnlockTriggersWarmResumeImmediately() {
        val pkg = "com.example.reader"
        tracker.onForegroundChanged(pkg, "MainActivity", 1_000L, warmResumeEnabled = true, miniProgramEnabled = true)

        tracker.onScreenOff(10_000L)
        tracker.onScreenUnlocked(20_000L)

        // Foreground returns only 150ms after unlock (< minInterruptGapMs), still valid unlock resume.
        val trigger = tracker.onForegroundChanged(
            packageName = pkg,
            activityName = "MainActivity",
            nowMs = 20_150L,
            warmResumeEnabled = true,
            miniProgramEnabled = true
        )
        assertEquals(SessionTrigger.WARM_RESUME, trigger)
        assertTrue(tracker.isWithinWarmResumeWindow(pkg, 20_150L))
        assertTrue(tracker.isWithinWarmResumeWindow(pkg, 25_150L))
        assertFalse(tracker.isWithinWarmResumeWindow(pkg, 25_151L))
    }

    @Test
    fun systemPickerSuppressesWarmResumeUntilRealPackageChangeOrUnlock() {
        val pkg = "com.deepseek.chat"
        tracker.onForegroundChanged(pkg, "MainActivity", 1_000L, warmResumeEnabled = true, miniProgramEnabled = true)

        tracker.onSystemPickerObserved(3_000L)
        tracker.onSystemUiInterrupt(3_100L)

        // Returning to same app after 4 seconds in photo picker MUST NOT trigger warm resume.
        assertEquals(
            SessionTrigger.NONE,
            tracker.onForegroundChanged(pkg, "MainActivity", 7_000L, warmResumeEnabled = true, miniProgramEnabled = true)
        )
        assertFalse(tracker.isWithinWarmResumeWindow(pkg, 7_000L))

        // Still suppressed on subsequent SystemUI interrupt until package change or unlock.
        tracker.onSystemUiInterrupt(8_000L)
        assertEquals(
            SessionTrigger.NONE,
            tracker.onForegroundChanged(pkg, "MainActivity", 10_000L, warmResumeEnabled = true, miniProgramEnabled = true)
        )
        assertFalse(tracker.isWithinWarmResumeWindow(pkg, 10_000L))

        // Screen unlock lifts suppression.
        tracker.onScreenOff(12_000L)
        tracker.onScreenUnlocked(15_000L)
        assertEquals(
            SessionTrigger.WARM_RESUME,
            tracker.onForegroundChanged(pkg, "MainActivity", 15_200L, warmResumeEnabled = true, miniProgramEnabled = true)
        )
        assertTrue(tracker.isWithinWarmResumeWindow(pkg, 15_200L))

        // Real package change also lifts suppression.
        tracker.onSystemPickerObserved(16_000L)
        assertFalse(tracker.isWithinWarmResumeWindow(pkg, 16_000L))
        tracker.onForegroundChanged("com.other.app", "OtherActivity", 17_000L, warmResumeEnabled = true, miniProgramEnabled = true)
        tracker.onSystemUiInterrupt(18_000L)
        assertEquals(
            SessionTrigger.WARM_RESUME,
            tracker.onForegroundChanged("com.other.app", "OtherActivity", 20_000L, warmResumeEnabled = true, miniProgramEnabled = true)
        )
        assertTrue(tracker.isWithinWarmResumeWindow("com.other.app", 20_000L))
    }

    @Test
    fun warmResumeDisabledDoesNotOpenWindow() {
        val pkg = "com.example.news"
        tracker.onForegroundChanged(pkg, "MainActivity", 1_000L, warmResumeEnabled = false, miniProgramEnabled = true)
        tracker.onScreenOff(2_000L)
        tracker.onScreenUnlocked(5_000L)

        assertEquals(
            SessionTrigger.NONE,
            tracker.onForegroundChanged(pkg, "MainActivity", 5_100L, warmResumeEnabled = false, miniProgramEnabled = true)
        )
        assertFalse(tracker.isWithinWarmResumeWindow(pkg, 5_100L))
    }

    @Test
    fun miniProgramHostDetectionMatchesWeChatAndAlipayAndExcludesPaymentAuth() {
        // WeChat mini-programs
        assertTrue(tracker.isMiniProgramHost("com.tencent.mm", "com.tencent.mm.plugin.appbrand.ui.AppBrandUI"))
        assertTrue(tracker.isMiniProgramHost("com.tencent.mm", "com.tencent.mm.plugin.appbrand.ui.AppBrandUI1"))
        assertTrue(tracker.isMiniProgramHost("com.tencent.mm", "com.tencent.mm.plugin.appbrand.ui.AppBrandPluginUI"))
        assertFalse(tracker.isMiniProgramHost("com.tencent.mm", "com.tencent.mm.ui.LauncherUI"))

        // Alipay mini-programs (must NOT falsely trip on "alipay" package segment containing "pay")
        assertTrue(
            tracker.isMiniProgramHost(
                "com.eg.android.AlipayGphone",
                "com.alipay.mobile.nebulax.xriver.activity.XRiverActivity"
            )
        )
        assertTrue(
            tracker.isMiniProgramHost(
                "com.eg.android.AlipayGphone",
                "com.alipay.mobile.nebulax.integration.mpaas.activity.NebulaActivity"
            )
        )
        assertTrue(
            tracker.isMiniProgramHost(
                "com.eg.android.AlipayGphone",
                "com.alipay.mobile.nebulacore.ui.H5Activity"
            )
        )
        assertTrue(
            tracker.isMiniProgramHost(
                "com.eg.android.AlipayGphone",
                "com.eg.android.AlipayGphone.XRiverActivity"
            )
        )

        // Alipay payment / auth / login / verify / password exclusions
        assertFalse(
            tracker.isMiniProgramHost(
                "com.eg.android.AlipayGphone",
                "com.alipay.mobile.nebulacore.ui.H5PayActivity"
            )
        )
        assertFalse(
            tracker.isMiniProgramHost(
                "com.eg.android.AlipayGphone",
                "com.alipay.mobile.cashier.H5Activity"
            )
        )
        assertFalse(
            tracker.isMiniProgramHost(
                "com.eg.android.AlipayGphone",
                "com.alipay.mobile.nebulax.activity.AuthXRiverActivity"
            )
        )
        assertFalse(
            tracker.isMiniProgramHost(
                "com.eg.android.AlipayGphone",
                "com.alipay.mobile.login.NebulaActivity"
            )
        )
        assertFalse(
            tracker.isMiniProgramHost(
                "com.eg.android.AlipayGphone",
                "com.alipay.mobile.nebulacore.ui.H5VerifyActivity"
            )
        )
        assertFalse(
            tracker.isMiniProgramHost(
                "com.eg.android.AlipayGphone",
                "com.alipay.mobile.nebulacore.ui.H5PasswordActivity"
            )
        )
        assertFalse(
            tracker.isMiniProgramHost(
                "com.eg.android.AlipayGphone",
                "com.alipay.mobile.pay.H5Activity"
            )
        )

        // Non-host package
        assertFalse(tracker.isMiniProgramHost("com.example.other", "AppBrandUI"))
        assertFalse(tracker.isMiniProgramHost(null, "AppBrandUI"))
        assertFalse(tracker.isMiniProgramHost("com.tencent.mm", null))
    }

    @Test
    fun miniProgramEnterSwitchAndExitManageSevenSecondWindow() {
        val wechat = "com.tencent.mm"
        val launcherUi = "com.tencent.mm.ui.LauncherUI"
        val appBrand0 = "com.tencent.mm.plugin.appbrand.ui.AppBrandUI"
        val appBrand1 = "com.tencent.mm.plugin.appbrand.ui.AppBrandUI1"

        assertEquals(
            SessionTrigger.NONE,
            tracker.onForegroundChanged(wechat, launcherUi, 1_000L, warmResumeEnabled = true, miniProgramEnabled = true)
        )
        assertFalse(tracker.isWithinMiniProgramWindow(wechat, launcherUi, 1_000L))

        // Enter mini-program from non-mini-program activity in WeChat
        assertEquals(
            SessionTrigger.MINI_PROGRAM_ENTERED,
            tracker.onForegroundChanged(wechat, appBrand0, 2_000L, warmResumeEnabled = true, miniProgramEnabled = true)
        )
        assertTrue(tracker.isWithinMiniProgramWindow(wechat, appBrand0, 2_000L))
        assertTrue(tracker.isWithinMiniProgramWindow(wechat, appBrand0, 9_000L))
        assertFalse(tracker.isWithinMiniProgramWindow(wechat, appBrand0, 9_001L))

        // Re-emitting same mini-program activity does NOT re-trigger
        assertEquals(
            SessionTrigger.NONE,
            tracker.onForegroundChanged(wechat, appBrand0, 9_500L, warmResumeEnabled = true, miniProgramEnabled = true)
        )
        assertFalse(tracker.isWithinMiniProgramWindow(wechat, appBrand0, 9_500L))

        // Switching to a different mini-program activity instance triggers a fresh 7s window
        assertEquals(
            SessionTrigger.MINI_PROGRAM_ENTERED,
            tracker.onForegroundChanged(wechat, appBrand1, 10_000L, warmResumeEnabled = true, miniProgramEnabled = true)
        )
        assertTrue(tracker.isWithinMiniProgramWindow(wechat, appBrand1, 16_999L))
        assertFalse(tracker.isWithinMiniProgramWindow(wechat, appBrand0, 10_500L))

        // Exiting back to WeChat main UI clears window
        assertEquals(
            SessionTrigger.NONE,
            tracker.onForegroundChanged(wechat, launcherUi, 12_000L, warmResumeEnabled = true, miniProgramEnabled = true)
        )
        assertFalse(tracker.isWithinMiniProgramWindow(wechat, appBrand1, 12_100L))

        // Re-entering appBrand0 triggers again
        assertEquals(
            SessionTrigger.MINI_PROGRAM_ENTERED,
            tracker.onForegroundChanged(wechat, appBrand0, 15_000L, warmResumeEnabled = true, miniProgramEnabled = true)
        )
        assertTrue(tracker.isWithinMiniProgramWindow(wechat, appBrand0, 15_000L))

        // Reset clears all windows
        tracker.reset()
        assertFalse(tracker.isWithinMiniProgramWindow(wechat, appBrand0, 15_100L))
    }
}
