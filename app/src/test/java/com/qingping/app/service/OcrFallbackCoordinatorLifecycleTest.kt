package com.qingping.app.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.view.accessibility.AccessibilityEvent
import com.qingping.app.engine.ocr.OcrSamplingGate
import com.qingping.app.engine.ocr.OcrSkipDecisionEngine
import com.qingping.app.engine.ocr.OcrTextBlock
import com.qingping.app.ocr.LocalOcrRecognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class OcrFallbackCoordinatorLifecycleTest {

    private class FakeLocalOcrRecognizer(
        private val closeLatch: CountDownLatch? = null
    ) : LocalOcrRecognizer {
        val closeCount = AtomicInteger(0)

        override suspend fun recognize(
            bitmap: Bitmap,
            recycleBitmapIfCancelled: Boolean,
            splashEngine: OcrSkipDecisionEngine?
        ): List<OcrTextBlock> = emptyList()

        override fun close() {
            closeCount.incrementAndGet()
            closeLatch?.countDown()
        }
    }

    private class StubAccessibilityService : AccessibilityService() {
        override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
        override fun onInterrupt() = Unit
    }

    @Test
    fun reportsOnlyActiveSessionInterruptionAndSafetyVetoOnce() {
        val diagnostics = mutableListOf<String>()
        val coordinator = OcrFallbackCoordinator(
            recognizer = FakeLocalOcrRecognizer(),
            elapsedTimeProvider = { 1200L },
            onDiagnostic = { _, _, _, outcome, reason -> diagnostics += "$outcome/$reason" }
        )
        try {
            coordinator.onPackageEntered("com.demo", 1000)
            coordinator.onSessionInvalidated("system_ui")
            coordinator.onSessionInvalidated("system_ui")
            coordinator.onPackageEntered("com.demo", 1100)
            coordinator.onLayer1SafetyVeto("sensitive_input")
            coordinator.onLayer1SafetyVeto("sensitive_input")
            assertEquals(listOf("INTERRUPTED/system_ui", "VETOED/sensitive_input"), diagnostics)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun onDisabledCancelsPendingJobsAndClosesRecognizerImmediately() {
        val fakeRecognizer = FakeLocalOcrRecognizer()
        val gate = OcrSamplingGate(
            splashWindowMs = 7_000L,
            initialSettleDelayMs = 5_000L
        )
        var nowMs = 1_000L
        val coordinator = OcrFallbackCoordinator(
            samplingGate = gate,
            recognizer = fakeRecognizer,
            currentPackageProvider = { "com.demo.app" },
            elapsedTimeProvider = { nowMs },
            idleUnloadDelayMs = 150L
        )
        try {
            val service = StubAccessibilityService()
            coordinator.onPackageEntered("com.demo.app", nowMs)
            coordinator.markRecognizerUsedForTest()
            coordinator.maybeScheduleFallback(
                service = service,
                packageName = "com.demo.app",
                activityName = "SplashActivity",
                elapsedNow = nowMs,
                hasAccessibilityAdEvidence = true,
                isAdActivity = true,
                hasProtectedAccessibilityNode = false,
                screenWidth = 1080,
                screenHeight = 2400,
                onScreenshotCapableChanged = {},
                onTapDecision = { _, _, _ -> }
            )
            coordinator.scheduleIdleUnloadForTest()
            assertTrue(coordinator.hasPendingJobsForTest())

            coordinator.onDisabled()

            assertFalse(coordinator.hasPendingJobsForTest())
            assertEquals(1, fakeRecognizer.closeCount.get())

            // Idle timer was cancelled and must not fire a redundant close().
            Thread.sleep(250L)
            assertEquals(1, fakeRecognizer.closeCount.get())
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun closeImmediatelyCancelsPendingJobsAndClosesRecognizer() {
        val fakeRecognizer = FakeLocalOcrRecognizer()
        val gate = OcrSamplingGate(
            splashWindowMs = 7_000L,
            initialSettleDelayMs = 5_000L
        )
        val coordinator = OcrFallbackCoordinator(
            samplingGate = gate,
            recognizer = fakeRecognizer,
            currentPackageProvider = { "com.demo.app" },
            elapsedTimeProvider = { 1_000L },
            idleUnloadDelayMs = 150L
        )
        coordinator.onPackageEntered("com.demo.app", 1_000L)
        coordinator.markRecognizerUsedForTest()
        coordinator.markTapResult(sessionId = gate.sessionId, succeeded = true)
        assertTrue(coordinator.hasPendingJobsForTest())

        coordinator.close()

        assertFalse(coordinator.hasPendingJobsForTest())
        assertEquals(1, fakeRecognizer.closeCount.get())

        // Cancelled scope and idle timer must not trigger another close().
        Thread.sleep(250L)
        assertEquals(1, fakeRecognizer.closeCount.get())
    }

    @Test
    fun idleTimeoutAutomaticallyClosesRecognizerWhenIdle() {
        val closeLatch = CountDownLatch(1)
        val fakeRecognizer = FakeLocalOcrRecognizer(closeLatch)
        val gate = OcrSamplingGate()
        val coordinator = OcrFallbackCoordinator(
            samplingGate = gate,
            recognizer = fakeRecognizer,
            currentPackageProvider = { "com.demo.app" },
            elapsedTimeProvider = { 1_000L },
            idleUnloadDelayMs = 150L
        )
        try {
            coordinator.onPackageEntered("com.demo.app", 1_000L)
            coordinator.markRecognizerUsedForTest()
            coordinator.markTapResult(sessionId = gate.sessionId, succeeded = true)

            assertEquals(0, fakeRecognizer.closeCount.get())
            assertTrue(coordinator.hasPendingJobsForTest())

            assertTrue(
                "Expected recognizer.close() to run automatically after idle timeout",
                closeLatch.await(2_000L, TimeUnit.MILLISECONDS)
            )
            assertEquals(1, fakeRecognizer.closeCount.get())
            assertFalse(coordinator.hasPendingJobsForTest())

            // Subsequent idle trigger without new OCR usage must not re-close.
            coordinator.markTapResult(sessionId = gate.sessionId, succeeded = false)
            Thread.sleep(250L)
            assertEquals(1, fakeRecognizer.closeCount.get())
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun idleTimeoutDoesNotCloseRecognizerWhileScheduledCaptureIsPending() {
        val fakeRecognizer = FakeLocalOcrRecognizer()
        val gate = OcrSamplingGate(
            splashWindowMs = 7_000L,
            initialSettleDelayMs = 5_000L
        )
        val coordinator = OcrFallbackCoordinator(
            samplingGate = gate,
            recognizer = fakeRecognizer,
            currentPackageProvider = { "com.demo.app" },
            elapsedTimeProvider = { 1_000L },
            idleUnloadDelayMs = 100L
        )
        try {
            val service = StubAccessibilityService()
            coordinator.onPackageEntered("com.demo.app", 1_000L)
            coordinator.markRecognizerUsedForTest()
            coordinator.maybeScheduleFallback(
                service = service,
                packageName = "com.demo.app",
                activityName = "SplashActivity",
                elapsedNow = 1_000L,
                hasAccessibilityAdEvidence = true,
                isAdActivity = true,
                hasProtectedAccessibilityNode = false,
                screenWidth = 1080,
                screenHeight = 2400,
                onScreenshotCapableChanged = {},
                onTapDecision = { _, _, _ -> }
            )
            coordinator.scheduleIdleUnloadForTest()

            Thread.sleep(250L)
            assertEquals(0, fakeRecognizer.closeCount.get())
        } finally {
            coordinator.close()
        }
    }
}
