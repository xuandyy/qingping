package com.qingping.app.service

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.app.NotificationManagerCompat
import com.qingping.app.model.AppConfig
import com.qingping.app.model.KeepAliveStatus

object KeepAliveInspector {

    const val SHIZUKU_DOWNLOAD_URL = "https://shizuku.rikka.app/zh-hans/download/"
    const val SHIZUKU_RELEASES_URL = "https://github.com/RikkaApps/Shizuku/releases/latest"

    fun inspect(context: Context, config: AppConfig): KeepAliveStatus {
        val accessibilityEnabled = isAccessibilityServiceEnabled(context)
        val accessibilityAlive = QingPingAccessibilityService.isRunning.value
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryIgnored = powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
        val notificationAllowed = NotificationManagerCompat.from(context).areNotificationsEnabled()
        val foregroundRunning = GuardianForegroundService.isRunning.value

        return KeepAliveStatus(
            accessibilityEnabled = accessibilityEnabled,
            accessibilityServiceAlive = accessibilityAlive,
            batteryOptimizationIgnored = batteryIgnored,
            notificationAllowed = notificationAllowed,
            keepAliveNotificationEnabled = config.keepAliveNotificationEnabled,
            foregroundServiceRunning = foregroundRunning,
            lastRecovery = GuardianForegroundService.lastRecovery(context),
            autoStartConfirmed = config.autoStartConfirmed,
            writeSecureSettingsGranted = AccessibilitySelfHealer.hasWriteSecureSettings(context),
            shizukuAvailability = ShizukuGrantHelper.inspectAvailability(context),
            selfHealInProgress = AccessibilitySelfHealer.isHealing.value
        )
    }

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        val pkg = context.packageName
        val fullCls = QingPingAccessibilityService::class.java.name
        val enabledServices = try {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        } catch (_: Throwable) {
            null
        }
        if (AccessibilitySelfHealer.containsService(enabledServices, pkg, fullCls)) {
            return true
        }
        return try {
            val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                ?: return false
            manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { info ->
                    val serviceInfo = info.resolveInfo?.serviceInfo
                    (serviceInfo != null &&
                        serviceInfo.packageName.equals(pkg, ignoreCase = true) &&
                        serviceInfo.name.equals(fullCls, ignoreCase = true)) ||
                        AccessibilitySelfHealer.matchesTargetComponent(info.id.orEmpty(), pkg, fullCls)
                }
        } catch (_: Throwable) {
            false
        }
    }

    fun openShizukuApp(context: Context): Boolean {
        val launchIntent = try {
            context.packageManager.getLaunchIntentForPackage(ShizukuGrantHelper.SHIZUKU_PACKAGE)
        } catch (_: Throwable) {
            null
        } ?: return false
        return startSafe(context, launchIntent)
    }

    fun openShizukuDownloadPage(context: Context): Boolean {
        return openViewUri(context, SHIZUKU_DOWNLOAD_URL)
    }

    fun openShizukuReleasesPage(context: Context): Boolean {
        return openViewUri(context, SHIZUKU_RELEASES_URL)
    }

    fun openShizukuInStore(context: Context): Boolean {
        if (openViewUri(context, "market://details?id=${ShizukuGrantHelper.SHIZUKU_PACKAGE}")) {
            return true
        }
        return openShizukuDownloadPage(context)
    }

    private fun openViewUri(context: Context, uri: String): Boolean {
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun openAccessibilitySettings(context: Context): Boolean {
        return startSafe(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    fun openBatteryOptimizationSettings(context: Context, alreadyIgnored: Boolean = false): Boolean {
        if (alreadyIgnored) {
            return startSafe(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        if (startSafe(context, direct)) return true
        return startSafe(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }

    fun openNotificationSettings(context: Context): Boolean {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        }
        if (startSafe(context, intent)) return true
        return openAppDetailsSettings(context)
    }

    fun openAppDetailsSettings(context: Context): Boolean {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        return startSafe(context, intent)
    }

    /**
     * 尝试按主流国产手机厂商路径直达自启动管理页，无法匹配时兜底跳转系统应用详情页。
     * 返回 true 表示命中了厂商专属入口，false 表示已走通用应用详情页兜底。
     */
    fun openAutoStartSettings(context: Context): Boolean {
        val candidates = listOf(
            // 小米 / 红米 / 澎湃 OS
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            // 华为 / 鸿蒙
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
            // 荣耀
            ComponentName("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            // OPPO / 一加 / Realme (ColorOS)
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
            // vivo / iQOO (OriginOS)
            ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
            // 三星
            ComponentName("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"),
            // 魅族
            ComponentName("com.meizu.safe", "com.meizu.safe.security.SHOW_APPSEC")
        )

        for (component in candidates) {
            val intent = Intent().apply {
                this.component = component
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (startSafe(context, intent)) return true
        }

        openAppDetailsSettings(context)
        return false
    }

    fun deviceBrandHint(): String {
        val brand = Build.MANUFACTURER.orEmpty().lowercase()
        return when {
            brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") ->
                "小米 / 澎湃：设置 → 应用设置 → 授权管理 → 自启动管理 → 允许「清屏」，并在多任务界面下拉锁定。"
            brand.contains("huawei") || brand.contains("honor") ->
                "华为 / 荣耀：设置 → 应用 → 应用启动管理 → 关闭自动管理，手动开启“允许自启动”和“允许后台活动”。"
            brand.contains("oppo") || brand.contains("oneplus") || brand.contains("realme") ->
                "OPPO / 一加：设置 → 应用 → 自启动 → 允许「清屏」，并在最近任务点击右上角锁定。"
            brand.contains("vivo") || brand.contains("iqoo") ->
                "vivo / iQOO：i 管家 → 应用管理 → 权限管理 → 自启动 → 允许「清屏」，电池设为“允许高耗电”。"
            else ->
                "通用安卓：在应用详情页中将电池设为“无限制”，并在系统自启动/后台管理中允许「清屏」运行。"
        }
    }

    private fun startSafe(context: Context, intent: Intent): Boolean {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }
}
