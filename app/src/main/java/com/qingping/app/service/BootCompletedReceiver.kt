package com.qingping.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val appContext = context.applicationContext
            // 仅当用户已开启无障碍服务时才尝试在开机后恢复常驻守护，避免未授权时弹出无意义常驻通知
            val enabled = KeepAliveInspector.isAccessibilityServiceEnabled(appContext)
            if (enabled) {
                GuardianForegroundService.sync(appContext, allowStartNew = true, fromBoot = true)
                if (!QingPingAccessibilityService.isRunning.value &&
                    AccessibilitySelfHealer.hasWriteSecureSettings(appContext)
                ) {
                    val pendingResult = goAsync()
                    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                        try {
                            withTimeoutOrNull(3_000L) {
                                AccessibilitySelfHealer.attemptRebindIfNeeded(
                                    appContext,
                                    force = false
                                )
                            }
                        } catch (_: Throwable) {
                        } finally {
                            pendingResult.finish()
                        }
                    }
                }
            }
        }
    }
}
