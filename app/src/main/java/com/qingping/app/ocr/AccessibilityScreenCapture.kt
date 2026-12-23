package com.qingping.app.ocr

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import androidx.annotation.RequiresApi
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executor
import kotlin.coroutines.resume

sealed interface ScreenCaptureResult {
    data class Captured(val bitmap: Bitmap) : ScreenCaptureResult

    data class Failed(
        val errorCode: Int,
        val isPermissionMissing: Boolean,
        val isRateLimited: Boolean,
        val isSecureWindow: Boolean
    ) : ScreenCaptureResult

    data object UnsupportedApi : ScreenCaptureResult
}

/**
 * Android 11+ (API 30+) in-memory accessibility screenshot capture helper.
 *
 * Privacy and resource invariants:
 * - Never writes frames to disk or logs pixel/window data.
 * - Always closes the [android.hardware.HardwareBuffer] and recycles the wrapped hardware [Bitmap].
 * - Always recycles the copied software [Bitmap] if the awaiting coroutine is cancelled.
 */
object AccessibilityScreenCapture {

    fun isDeviceSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    fun isServiceScreenshotCapable(service: AccessibilityService): Boolean {
        if (!isDeviceSupported()) return false
        return Api30Impl.isServiceScreenshotCapable(service)
    }

    suspend fun captureFrame(
        service: AccessibilityService,
        executor: Executor
    ): ScreenCaptureResult {
        if (!isDeviceSupported()) {
            return ScreenCaptureResult.UnsupportedApi
        }
        return Api30Impl.captureFrame(service, executor)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private object Api30Impl {

        // Matches AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW (API 34+, value 6)
        // without requiring runtime lookup on API 30-33.
        private const val ERROR_SECURE_WINDOW = 6

        fun isServiceScreenshotCapable(service: AccessibilityService): Boolean {
            return try {
                val capabilities = service.serviceInfo?.capabilities ?: 0
                (capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) != 0
            } catch (_: Throwable) {
                false
            }
        }

        suspend fun captureFrame(
            service: AccessibilityService,
            executor: Executor
        ): ScreenCaptureResult = suspendCancellableCoroutine { continuation ->
            val callback = object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    val hardwareBuffer = screenshot.hardwareBuffer
                    val colorSpace = screenshot.colorSpace
                    var hardwareBitmap: Bitmap? = null
                    var softwareBitmap: Bitmap? = null
                    var ownershipTransferred = false

                    try {
                        if (!continuation.isActive) {
                            return
                        }

                        hardwareBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                        if (hardwareBitmap == null) {
                            if (continuation.isActive) {
                                continuation.resume(
                                    mapFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
                                )
                            }
                            return
                        }

                        softwareBitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                        if (softwareBitmap == null) {
                            if (continuation.isActive) {
                                continuation.resume(
                                    mapFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
                                )
                            }
                            return
                        }

                        if (continuation.isActive) {
                            ownershipTransferred = true
                            val capturedBitmap = softwareBitmap
                            continuation.resume(ScreenCaptureResult.Captured(capturedBitmap)) { _, captured, _ ->
                                if (!captured.bitmap.isRecycled) {
                                    captured.bitmap.recycle()
                                }
                            }
                        }
                    } catch (_: Throwable) {
                        if (continuation.isActive && !ownershipTransferred) {
                            continuation.resume(
                                mapFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
                            )
                        }
                    } finally {
                        if (!ownershipTransferred) {
                            softwareBitmap?.let { bmp ->
                                if (!bmp.isRecycled) {
                                    bmp.recycle()
                                }
                            }
                        }
                        hardwareBitmap?.let { bmp ->
                            if (!bmp.isRecycled) {
                                bmp.recycle()
                            }
                        }
                        try {
                            hardwareBuffer.close()
                        } catch (_: Throwable) {
                        }
                    }
                }

                override fun onFailure(errorCode: Int) {
                    if (continuation.isActive) {
                        continuation.resume(mapFailure(errorCode))
                    }
                }
            }

            try {
                service.takeScreenshot(Display.DEFAULT_DISPLAY, executor, callback)
            } catch (securityError: SecurityException) {
                if (continuation.isActive) {
                    continuation.resume(
                        mapFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS)
                    )
                }
            } catch (_: Throwable) {
                if (continuation.isActive) {
                    continuation.resume(
                        mapFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
                    )
                }
            }
        }

        private fun mapFailure(errorCode: Int): ScreenCaptureResult.Failed {
            val isPermissionMissing =
                errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS
            val isRateLimited =
                errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
            val isSecureWindow =
                errorCode == ERROR_SECURE_WINDOW ||
                    errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW

            return ScreenCaptureResult.Failed(
                errorCode = errorCode,
                isPermissionMissing = isPermissionMissing,
                isRateLimited = isRateLimited,
                isSecureWindow = isSecureWindow
            )
        }
    }
}
