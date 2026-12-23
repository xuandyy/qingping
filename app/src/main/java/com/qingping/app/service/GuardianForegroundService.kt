package com.qingping.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.qingping.app.MainActivity
import com.qingping.app.QingPingApp
import com.qingping.app.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class GuardianForegroundService : Service() {

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val fromBoot = intent?.getBooleanExtra("fromBoot", false) == true
        if (!canShowGuardian(this)) {
            saveRecovery(this, "未启动：请核对授权与通知", fromBoot)
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val notification = buildNotification(this)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            _isRunning.value = true
            saveRecovery(this, "守护通知已启动", fromBoot)
        } catch (e: Exception) {
            saveRecovery(this, "守护通知启动失败：" + e.javaClass.simpleName, fromBoot)
            _isRunning.value = false
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        _isRunning.value = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "qingping_guardian_channel"
        private const val NOTIFICATION_ID = 1001

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _recoveryChange = MutableStateFlow(0L)
        val recoveryChange: StateFlow<Long> = _recoveryChange.asStateFlow()
        private const val BOOT = "开机或更新"
        private const val NORMAL = "应用或服务请求"
        fun lastRecovery(context: Context): String? {
            val prefs = context.getSharedPreferences("guardian_status", Context.MODE_PRIVATE)
            return listOfNotNull(prefs.getString("boot", null), prefs.getString("last", null)).joinToString("\n").ifBlank { null }
        }

        private fun saveRecovery(context: Context, text: String, boot: Boolean = false) {
            val time = java.text.DateFormat.getDateTimeInstance().format(java.util.Date())
            context.getSharedPreferences("guardian_status", Context.MODE_PRIVATE).edit()
                .putString(if (boot) "boot" else "last", "$time · ${if (boot) BOOT else NORMAL}：$text").apply()
            _recoveryChange.value += 1L
        }

        private fun canShowGuardian(context: Context): Boolean {
            val config = QingPingApp.from(context).repository.config.value
            if (!config.masterEnabled || !config.keepAliveNotificationEnabled ||
                !NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            return manager.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE &&
                (QingPingAccessibilityService.isRunning.value || KeepAliveInspector.isAccessibilityServiceEnabled(context))
        }

        private fun ensureChannel(context: Context) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "清屏常驻守护",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "保持清屏在后台稳定运行并展示今日拦截次数"
                    setShowBadge(false)
                }
                manager.createNotificationChannel(channel)
            }
        }

        private fun buildNotification(context: Context): Notification {
            val repo = QingPingApp.from(context).repository
            val config = repo.config.value
            val summary = repo.notificationTotals() // No SQLite I/O on the service/main thread.
            val serviceAlive = QingPingAccessibilityService.isRunning.value

            val title = when {
                !serviceAlive -> "清屏 · 等待系统连接无障碍服务"
                !config.masterEnabled -> "清屏 · 已暂停守护"
                else -> "清屏守护运行中"
            }

            val text = when {
                !serviceAlive -> "点此查看无障碍授权及连接状态"
                summary == null -> "已连接 · 点此查看拦截记录"
                else -> "今日已拦截 ${summary.todayCount} 次 · 累计 ${summary.totalCount} 次"
            }

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                0,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_qingping)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setContentIntent(pendingIntent)
                .build()
        }

        /**
         * 同步常驻通知状态：
         * - 若已在运行，仅原地刷新通知（避免反复调用 startForegroundService）；
         * - 仅当 allowStartNew == true 且通知权限和开关均允许时才启动新前台服务。
         */
        fun sync(context: Context, allowStartNew: Boolean = true, fromBoot: Boolean = false) {
            val appContext = context.applicationContext
            if (!canShowGuardian(appContext)) {
                if (fromBoot) saveRecovery(appContext, "未启动常驻通知：请核对守护开关、无障碍与通知设置", true)
                if (_isRunning.value) stop(appContext)
                return
            }

            if (_isRunning.value) {
                try {
                    ensureChannel(appContext)
                    val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    manager.notify(NOTIFICATION_ID, buildNotification(appContext))
                    if (fromBoot) saveRecovery(appContext, "常驻通知已运行", true)
                } catch (e: Exception) {
                    saveRecovery(appContext, "通知刷新失败：" + e.javaClass.simpleName, fromBoot)
                }
            } else if (allowStartNew) {
                startNew(appContext, fromBoot)
            }
        }

        private fun startNew(context: Context, fromBoot: Boolean) {
            val intent = Intent(context, GuardianForegroundService::class.java).putExtra("fromBoot", fromBoot)
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                saveRecovery(context, "系统未启动守护通知：" + e.javaClass.simpleName, fromBoot)
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, GuardianForegroundService::class.java))
            } catch (_: Exception) {
            } finally {
                _isRunning.value = false
            }
        }
    }
}
