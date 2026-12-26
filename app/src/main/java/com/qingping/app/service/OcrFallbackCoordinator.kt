package com.qingping.app.service

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.qingping.app.engine.ocr.ButtonShapeEvidence
import com.qingping.app.engine.ocr.OcrMatchDecision
import com.qingping.app.engine.ocr.OcrSamplingGate
import com.qingping.app.engine.ocr.OcrScreenContext
import com.qingping.app.engine.ocr.OcrSkipDecisionEngine
import com.qingping.app.engine.ocr.ScheduleDecision
import com.qingping.app.engine.rules.CustomOcrRule
import com.qingping.app.ocr.AccessibilityScreenCapture
import com.qingping.app.ocr.LocalOcrRecognizer
import com.qingping.app.ocr.MiniProgramOcrCornerHelper
import com.qingping.app.ocr.MlKitChineseOcrRecognizer
import com.qingping.app.ocr.PixelButtonShapeAnalyzer
import com.qingping.app.ocr.ScreenCaptureResult
import com.qingping.app.ocr.TopRightCornerOcrHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Coordinates Layer 2 local OCR fallback strictly off the AccessibilityService main event loop.
 *
 * Privacy and resource invariants:
 * - Captures and analyzes frames strictly in memory; never logs OCR text or writes images to disk.
 * - Always recycles captured bitmaps in `finally` before dispatching any tap callback.
 * - Immediately cancels pending scheduled or in-flight captures on package switch, Layer 1 hit,
 *   Layer 1 safety veto, system UI interrupt, or feature disable.
 */
class OcrFallbackCoordinator(
    private val samplingGate: OcrSamplingGate = OcrSamplingGate(),
    private val decisionEngine: OcrSkipDecisionEngine = OcrSkipDecisionEngine(),
    private val recognizer: LocalOcrRecognizer = MlKitChineseOcrRecognizer(),
    private val currentPackageProvider: () -> String? = { samplingGate.activePackage },
    private val elapsedTimeProvider: () -> Long = { SystemClock.elapsedRealtime() },
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
    private val idleUnloadDelayMs: Long = DEFAULT_IDLE_UNLOAD_DELAY_MS,
    private val onDiagnostic: ((packageName: String, activityName: String?, stage: String, outcomeCode: String, reasonCode: String) -> Unit)? = null
) {
    private data class FallbackRequest(
        val service: AccessibilityService,
        val packageName: String,
        val activityName: String?,
        val hasAccessibilityAdEvidence: Boolean,
        val isAdActivity: Boolean,
        val hasProtectedAccessibilityNode: Boolean,
        val screenWidth: Int,
        val screenHeight: Int,
        val isMiniProgramHost: Boolean,
        val customOcrRules: List<CustomOcrRule>,
        val onScreenshotCapableChanged: (Boolean) -> Unit,
        val onTapDecision: (sessionId: Long, packageName: String, decision: OcrMatchDecision.TapTarget) -> Unit
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val captureExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "qingping-ocr-capture").apply { isDaemon = true }
    }

    private val jobLock = Any()
    private var scheduledJob: Job? = null
    private var scheduledSessionId: Long = -1L
    private var activeCaptureJob: Job? = null
    private var idleUnloadJob: Job? = null
    private var recognizerUsedSinceLastClose: Boolean = false
    private var latestRequest: FallbackRequest? = null

    @Volatile
    private var closed: Boolean = false

    fun onPackageEntered(packageName: String, elapsedNow: Long) {
        if (closed) return
        cancelAllJobsAndClearRequest()
        samplingGate.onPackageEntered(packageName, elapsedNow)
        scheduleIdleUnload()
    }

    private fun reportActiveSession(outcome: String, reason: String) {
        val pkg = samplingGate.activePackage ?: return
        val now = elapsedTimeProvider()
        val id = samplingGate.sessionId
        if (samplingGate.needsRecheck(id, pkg, now) || samplingGate.isSessionStillValid(id, pkg, now)) {
            val request = synchronized(jobLock) { latestRequest }
            onDiagnostic?.invoke(pkg, request?.activityName, STAGE_LAYER2_OCR, outcome, reason)
        }
    }

    fun onSessionInvalidated(reason: String) {
        if (reason != "ignored_pkg") reportActiveSession("INTERRUPTED", reason)
        cancelAllJobsAndClearRequest()
        samplingGate.onSessionInvalidated(reason)
        if (!closed) {
            scheduleIdleUnload()
        }
    }

    fun onLayer1Handled() {
        cancelAllJobsAndClearRequest()
        samplingGate.onLayer1Handled()
        if (!closed) {
            scheduleIdleUnload()
        }
    }

    fun pauseForRecheck(pkg: String, activity: String?, reason: String, rescan: () -> Unit) {
        val id = samplingGate.pauseForRecheck(pkg, elapsedTimeProvider()) ?: return
        cancelAllJobsAndClearRequest()
        scheduleIdleUnload()
        onDiagnostic?.invoke(pkg, activity, STAGE_LAYER2_OCR, "PAUSED", reason)
        // One fresh accessibility scan only. A persistent field cannot start a polling loop.
        mainHandler.postDelayed({
            if (!closed && currentPackageProvider() == pkg &&
                samplingGate.needsRecheck(id, pkg, elapsedTimeProvider())
            ) rescan()
        }, 450L)
    }

    fun onLayer1SafetyVeto(reason: String? = null) {
        if (reason != null) reportActiveSession("VETOED", reason)
        cancelAllJobsAndClearRequest()
        samplingGate.onLayer1SafetyVeto()
        if (!closed) {
            scheduleIdleUnload()
        }
    }

    fun onDisabled() {
        synchronized(jobLock) {
            cancelAllJobsAndClearRequestLocked()
            cancelIdleUnloadJobLocked()
            recognizerUsedSinceLastClose = false
        }
        if (samplingGate.activePackage != null || samplingGate.lastInvalidationReason != REASON_DISABLED) {
            samplingGate.onSessionInvalidated(REASON_DISABLED)
        }
        recognizer.close()
    }

    fun isSessionStillValid(
        sessionId: Long,
        currentPackage: String?,
        elapsedNow: Long
    ): Boolean {
        if (closed) return false
        return samplingGate.isSessionStillValid(sessionId, currentPackage, elapsedNow)
    }

    fun markTapResult(sessionId: Long, succeeded: Boolean, failure: String? = null) {
        if (failure != null && sessionId == samplingGate.sessionId) reportActiveSession("TAP_ABORTED", failure)
        samplingGate.markCaptureFinished(sessionId, succeededTap = succeeded)
        if (!closed) {
            scheduleIdleUnload()
        }
    }

    fun maybeScheduleFallback(
        service: AccessibilityService,
        packageName: String,
        activityName: String?,
        elapsedNow: Long,
        hasAccessibilityAdEvidence: Boolean,
        isAdActivity: Boolean,
        hasProtectedAccessibilityNode: Boolean,
        screenWidth: Int,
        screenHeight: Int,
        onScreenshotCapableChanged: (Boolean) -> Unit,
        onTapDecision: (sessionId: Long, packageName: String, decision: OcrMatchDecision.TapTarget) -> Unit,
        isMiniProgramHost: Boolean = false,
        customOcrRules: List<CustomOcrRule> = emptyList(),
        completeTree: Boolean = true
    ) {
        if (closed) return
        if (hasProtectedAccessibilityNode) {
            cancelScheduledJobOnly()
            return
        }

        if (completeTree && samplingGate.resumeAfterSafeScan(packageName, elapsedNow)) {
            onDiagnostic?.invoke(packageName, activityName, STAGE_LAYER2_OCR, "RESUMED", "fresh_safe_tree")
        }
        val request = FallbackRequest(
            service = service,
            packageName = packageName,
            activityName = activityName,
            hasAccessibilityAdEvidence = hasAccessibilityAdEvidence,
            isAdActivity = isAdActivity,
            hasProtectedAccessibilityNode = false,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            isMiniProgramHost = isMiniProgramHost,
            customOcrRules = customOcrRules,
            onScreenshotCapableChanged = onScreenshotCapableChanged,
            onTapDecision = onTapDecision
        )

        synchronized(jobLock) {
            if (closed) return
            if (samplingGate.activePackage == packageName) {
                latestRequest = request
            }
        }

        scheduleFromGate(request, elapsedNow)
    }

    fun close() {
        closed = true
        synchronized(jobLock) {
            cancelAllJobsAndClearRequestLocked()
            cancelIdleUnloadJobLocked()
            recognizerUsedSinceLastClose = false
        }
        samplingGate.onSessionInvalidated(REASON_CLOSED)
        scope.cancel()
        captureExecutor.shutdownNow()
        recognizer.close()
    }

    private fun scheduleFromGate(request: FallbackRequest, elapsedNow: Long) {
        if (closed || request.hasProtectedAccessibilityNode) return
        when (val schedule = samplingGate.evaluateSchedule(request.packageName, elapsedNow)) {
            is ScheduleDecision.Skip -> return
            is ScheduleDecision.DelayUntil -> {
                synchronized(jobLock) {
                    if (closed) return
                    if (scheduledJob?.isActive == true && scheduledSessionId == schedule.sessionId) {
                        return
                    }
                    scheduledJob?.cancel()
                    scheduledSessionId = schedule.sessionId
                    scheduledJob = scope.launch {
                        delay(schedule.delayMs)
                        val wakeNow = elapsedTimeProvider()
                        val latest = synchronized(jobLock) {
                            if (scheduledSessionId == schedule.sessionId) {
                                scheduledJob = null
                                scheduledSessionId = -1L
                            }
                            latestRequest
                        } ?: return@launch
                        if (closed || latest.hasProtectedAccessibilityNode) return@launch
                        val activePkg = currentPackageProvider()
                        if (activePkg != latest.packageName) return@launch
                        if (!samplingGate.isSessionStillValid(schedule.sessionId, activePkg, wakeNow)) {
                            return@launch
                        }
                        launchCapture(schedule.sessionId, latest, wakeNow)
                    }
                }
            }

            is ScheduleDecision.CaptureNow -> {
                cancelScheduledJobOnly()
                launchCapture(schedule.sessionId, request, elapsedNow)
            }
        }
    }

    private fun launchCapture(sessionId: Long, request: FallbackRequest, elapsedNow: Long) {
        synchronized(jobLock) {
            if (closed) return
            if (activeCaptureJob?.isActive == true) return
            cancelIdleUnloadJobLocked()
            activeCaptureJob = scope.launch {
                val selfJob = coroutineContext[Job]
                var shouldScheduleNext = false
                try {
                    shouldScheduleNext = executeCapture(sessionId, request, elapsedNow)
                } finally {
                    val shouldIdleUnloadNow = synchronized(jobLock) {
                        if (activeCaptureJob === selfJob) {
                            activeCaptureJob = null
                        }
                        !closed &&
                            !shouldScheduleNext &&
                            recognizerUsedSinceLastClose &&
                            activeCaptureJob?.isActive != true &&
                            scheduledJob?.isActive != true
                    }
                    if (shouldIdleUnloadNow) {
                        scheduleIdleUnload()
                    }
                }
                if (shouldScheduleNext) {
                    scheduleNextIfNeeded(sessionId, request)
                    val shouldIdleUnloadAfterSkip = synchronized(jobLock) {
                        !closed &&
                            recognizerUsedSinceLastClose &&
                            activeCaptureJob?.isActive != true &&
                            scheduledJob?.isActive != true
                    }
                    if (shouldIdleUnloadAfterSkip) {
                        scheduleIdleUnload()
                    }
                }
            }
        }
    }

    private suspend fun executeCapture(
        sessionId: Long,
        request: FallbackRequest,
        startElapsed: Long
    ): Boolean {
        if (closed || request.hasProtectedAccessibilityNode) return false
        if (!samplingGate.markCaptureStarted(sessionId, startElapsed)) return false

        var dispatchedTap = false
        var shouldScheduleNext = false
        try {
            when (val capture = AccessibilityScreenCapture.captureFrame(request.service, captureExecutor)) {
                is ScreenCaptureResult.UnsupportedApi -> {
                    reportDiagnostic(request, OUTCOME_CAPTURE_FAILED, "unsupported_api")
                    onSessionInvalidated("unsupported_api")
                }

                is ScreenCaptureResult.Failed -> {
                    when {
                        capture.isPermissionMissing -> {
                            reportDiagnostic(request, OUTCOME_CAPTURE_FAILED, "screenshot_permission_missing")
                            request.onScreenshotCapableChanged(false)
                            onSessionInvalidated("screenshot_permission_missing")
                        }

                        capture.isSecureWindow -> {
                            reportDiagnostic(request, OUTCOME_CAPTURE_FAILED, "secure_window")
                            onLayer1SafetyVeto()
                        }

                        else -> {
                            val reason = if (capture.isRateLimited) {
                                "capture_rate_limited"
                            } else {
                                "capture_error_${capture.errorCode}"
                            }
                            reportDiagnostic(request, OUTCOME_CAPTURE_FAILED, reason)
                            samplingGate.markCaptureFinished(sessionId, succeededTap = false)
                            shouldScheduleNext = true
                        }
                    }
                }

                is ScreenCaptureResult.Captured -> {
                    val bitmap = capture.bitmap
                    var handedOffToRecognizer = false
                    val decision: OcrMatchDecision? = try {
                        request.onScreenshotCapableChanged(true)
                        val beforeOcrNow = elapsedTimeProvider()
                        if (closed || !samplingGate.isSessionStillValid(
                                sessionId = sessionId,
                                currentPackage = currentPackageProvider(),
                                elapsedNow = beforeOcrNow
                            )
                        ) {
                            null
                        } else {
                            val bmpWidth = bitmap.width
                            val bmpHeight = bitmap.height
                            val canInvokeOcr = synchronized(jobLock) {
                                if (closed || activeCaptureJob?.isActive != true) {
                                    false
                                } else {
                                    recognizerUsedSinceLastClose = true
                                    true
                                }
                            }
                            if (!canInvokeOcr) {
                                null
                            } else {
                                val blocks = try {
                                    if (request.isMiniProgramHost) {
                                        MiniProgramOcrCornerHelper.recognizeWithTopLeftCorner(
                                            bitmap = bitmap,
                                            recognizer = recognizer,
                                            recycleBitmapIfCancelled = true
                                        )
                                    } else {
                                        TopRightCornerOcrHelper.recognizeWithCornerFallback(
                                            bitmap = bitmap,
                                            recognizer = recognizer,
                                            decisionEngine = decisionEngine,
                                            recycleBitmapIfCancelled = true
                                        )
                                    }
                                } catch (ce: CancellationException) {
                                    handedOffToRecognizer = true
                                    throw ce
                                }
                                val afterOcrNow = elapsedTimeProvider()
                                if (closed || !samplingGate.isSessionStillValid(
                                        sessionId = sessionId,
                                        currentPackage = currentPackageProvider(),
                                        elapsedNow = afterOcrNow
                                    )
                                ) {
                                    null
                                } else {
                                    val candidates = decisionEngine.findSkipCandidates(
                                        textBlocks = blocks,
                                        screenWidth = bmpWidth,
                                        screenHeight = bmpHeight,
                                        customOcrRules = request.customOcrRules,
                                        packageName = request.packageName
                                    )
                                    val shapeByBlockId: Map<Int, ButtonShapeEvidence> = if (candidates.isEmpty()) {
                                        emptyMap()
                                    } else {
                                        buildMap(candidates.size) {
                                            for (candidate in candidates) {
                                                put(
                                                    candidate.id,
                                                    PixelButtonShapeAnalyzer.analyzeCandidate(bitmap, candidate.bounds)
                                                )
                                            }
                                        }
                                    }

                                    val rawDecision = decisionEngine.evaluate(
                                        OcrScreenContext(
                                            packageName = request.packageName,
                                            activityName = request.activityName,
                                            screenWidth = bmpWidth,
                                            screenHeight = bmpHeight,
                                            textBlocks = blocks,
                                            shapeByBlockId = shapeByBlockId,
                                            hasAccessibilityAdEvidence = request.hasAccessibilityAdEvidence,
                                            isAdActivity = request.isAdActivity,
                                            hasProtectedAccessibilityNode = request.hasProtectedAccessibilityNode,
                                            isMiniProgramHost = request.isMiniProgramHost,
                                            customOcrRules = request.customOcrRules
                                        )
                                    )
                                    scaleDecisionIfNeeded(
                                        decision = rawDecision,
                                        bitmapWidth = bmpWidth,
                                        bitmapHeight = bmpHeight,
                                        displayWidth = request.screenWidth,
                                        displayHeight = request.screenHeight
                                    )
                                }
                            }
                        }
                    } finally {
                        if (!handedOffToRecognizer && !bitmap.isRecycled) {
                            bitmap.recycle()
                        }
                    }

                    // Bitmap is guaranteed recycled before any tap dispatch or follow-up scheduling.
                    when (decision) {
                        null -> {
                            samplingGate.markCaptureFinished(sessionId, succeededTap = false)
                        }

                        is OcrMatchDecision.TapTarget -> {
                            val now = elapsedTimeProvider()
                            if (!closed && samplingGate.isSessionStillValid(
                                    sessionId = sessionId,
                                    currentPackage = currentPackageProvider(),
                                    elapsedNow = now
                                )
                            ) {
                                dispatchedTap = true
                                val posted = mainHandler.post {
                                    val dispatchNow = elapsedTimeProvider()
                                    if (closed || !samplingGate.isSessionStillValid(
                                            sessionId = sessionId,
                                            currentPackage = currentPackageProvider(),
                                            elapsedNow = dispatchNow
                                        )
                                    ) {
                                        samplingGate.markCaptureFinished(sessionId, succeededTap = false)
                                        return@post
                                    }
                                    try {
                                        request.onTapDecision(sessionId, request.packageName, decision)
                                    } catch (_: Throwable) {
                                        samplingGate.markCaptureFinished(sessionId, succeededTap = false)
                                    }
                                }
                                if (!posted) {
                                    dispatchedTap = false
                                    samplingGate.markCaptureFinished(sessionId, succeededTap = false)
                                }
                            } else {
                                samplingGate.markCaptureFinished(sessionId, succeededTap = false)
                            }
                        }

                        is OcrMatchDecision.NoAction -> {
                            reportDiagnostic(request, OUTCOME_SKIPPED_NO_ACTION, decision.reason)
                            if (decision.reason == "protected_ui_detected" ||
                                decision.reason == "protected_accessibility_node" ||
                                decision.reason == "protected_package"
                            ) {
                                onLayer1SafetyVeto()
                            } else if (decision.reason == "normal_app_ui_detected" &&
                                !request.isAdActivity &&
                                !OcrSkipDecisionEngine.isDedicatedSplashActivity(request.activityName)
                            ) {
                                samplingGate.markCaptureFinished(sessionId, succeededTap = true)
                            } else {
                                samplingGate.markCaptureFinished(sessionId, succeededTap = false)
                                shouldScheduleNext = true
                            }
                        }
                    }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            reportDiagnostic(request, OUTCOME_CAPTURE_FAILED, "ocr_processing_error")
            samplingGate.markCaptureFinished(sessionId, succeededTap = false)
        } finally {
            if (!dispatchedTap) {
                samplingGate.markCaptureFinished(sessionId, succeededTap = false)
            }
        }
        return shouldScheduleNext
    }

    private fun scheduleNextIfNeeded(sessionId: Long, fallbackRequest: FallbackRequest) {
        if (closed) return
        val now = elapsedTimeProvider()
        val activePkg = currentPackageProvider()
        if (!samplingGate.isSessionStillValid(sessionId, activePkg, now)) return
        val latest = synchronized(jobLock) { latestRequest }
        val nextRequest = if (latest != null && latest.packageName == fallbackRequest.packageName) {
            latest
        } else {
            fallbackRequest
        }
        if (nextRequest.hasProtectedAccessibilityNode) return
        scheduleFromGate(nextRequest, now)
    }

    private fun scaleDecisionIfNeeded(
        decision: OcrMatchDecision,
        bitmapWidth: Int,
        bitmapHeight: Int,
        displayWidth: Int,
        displayHeight: Int
    ): OcrMatchDecision {
        if (decision !is OcrMatchDecision.TapTarget) return decision
        if (bitmapWidth <= 0 || bitmapHeight <= 0 || displayWidth <= 0 || displayHeight <= 0) {
            return decision
        }
        if (bitmapWidth == displayWidth && bitmapHeight == displayHeight) {
            return decision
        }
        val scaledX = (decision.tapX.toFloat() * displayWidth / bitmapWidth).roundToInt()
            .coerceIn(1, (displayWidth - 1).coerceAtLeast(1))
        val scaledY = (decision.tapY.toFloat() * displayHeight / bitmapHeight).roundToInt()
            .coerceIn(1, (displayHeight - 1).coerceAtLeast(1))
        return decision.copy(tapX = scaledX, tapY = scaledY)
    }

    private fun scheduleIdleUnload() {
        synchronized(jobLock) {
            if (closed || idleUnloadDelayMs <= 0L || !recognizerUsedSinceLastClose) {
                return
            }
            idleUnloadJob?.cancel()
            idleUnloadJob = scope.launch {
                val selfJob = coroutineContext[Job]
                delay(idleUnloadDelayMs)
                synchronized(jobLock) {
                    if (idleUnloadJob === selfJob) {
                        idleUnloadJob = null
                    }
                    if (!closed &&
                        activeCaptureJob?.isActive != true &&
                        scheduledJob?.isActive != true &&
                        recognizerUsedSinceLastClose
                    ) {
                        recognizerUsedSinceLastClose = false
                        recognizer.close()
                    }
                }
            }
        }
    }

    private fun cancelScheduledJobOnly() {
        synchronized(jobLock) {
            scheduledJob?.cancel()
            scheduledJob = null
            scheduledSessionId = -1L
        }
    }

    private fun cancelAllJobsAndClearRequest() {
        synchronized(jobLock) {
            cancelAllJobsAndClearRequestLocked()
        }
    }

    private fun cancelAllJobsAndClearRequestLocked() {
        scheduledJob?.cancel()
        scheduledJob = null
        scheduledSessionId = -1L
        activeCaptureJob?.cancel()
        activeCaptureJob = null
        latestRequest = null
    }

    private fun cancelIdleUnloadJobLocked() {
        idleUnloadJob?.cancel()
        idleUnloadJob = null
    }

    internal fun markRecognizerUsedForTest() {
        synchronized(jobLock) {
            if (!closed) {
                recognizerUsedSinceLastClose = true
            }
        }
    }

    internal fun scheduleIdleUnloadForTest() {
        scheduleIdleUnload()
    }

    internal fun hasPendingJobsForTest(): Boolean {
        return synchronized(jobLock) {
            scheduledJob?.isActive == true ||
                activeCaptureJob?.isActive == true ||
                idleUnloadJob?.isActive == true
        }
    }

    private fun reportDiagnostic(
        request: FallbackRequest,
        outcomeCode: String,
        reasonCode: String
    ) {
        val stage = if (request.isMiniProgramHost) STAGE_MINI_PROGRAM_OCR else STAGE_LAYER2_OCR
        try {
            onDiagnostic?.invoke(request.packageName, request.activityName, stage, outcomeCode, reasonCode)
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val DEFAULT_IDLE_UNLOAD_DELAY_MS = 120_000L
        private const val REASON_DISABLED = "disabled"
        private const val REASON_CLOSED = "closed"
        private const val STAGE_LAYER2_OCR = "LAYER2_OCR"
        private const val STAGE_MINI_PROGRAM_OCR = "MINI_PROGRAM_OCR"
        private const val OUTCOME_SKIPPED_NO_ACTION = "SKIPPED_NO_ACTION"
        private const val OUTCOME_CAPTURE_FAILED = "CAPTURE_FAILED"
    }
}
