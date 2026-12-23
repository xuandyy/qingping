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
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            _isRunning.value = false
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification()
        try {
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
        } catch (_: Exception) {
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

    private fun ensureChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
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

    private fun buildNotification(): Notification {
        val repo = QingPingApp.from(this).repository
        val config = repo.config.value
        val summary = repo.getSummary()
        val serviceAlive = QingPingAccessibilityService.isRunning.value ||
            KeepAliveInspector.isAccessibilityServiceEnabled(this)

        val title = when {
            !serviceAlive -> "清屏 · 等待开启无障碍服务"
            !config.masterEnabled -> "清屏 · 已暂停守护"
            else -> "清屏守护运行中"
        }

        val text = when {
            !serviceAlive -> "点此打开清屏，按指引完成保活与无障碍授权"
            else -> "今日已拦截 ${summary.todayCount} 次 · 累计 ${summary.totalCount} 次"
        }

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(pendingIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "qingping_guardian_channel"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_START = "com.qingping.app.action.START_GUARDIAN"
        private const val ACTION_STOP = "com.qingping.app.action.STOP_GUARDIAN"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun sync(context: Context) {
            val app = QingPingApp.from(context)
            val enabled = app.repository.config.value.keepAliveNotificationEnabled
            val notificationsAllowed = NotificationManagerCompat.from(context).areNotificationsEnabled()
            if (enabled && notificationsAllowed) {
                startOrUpdate(context)
            } else if (_isRunning.value) {
                stop(context)
            }
        }

        fun startOrUpdate(context: Context) {
            val intent = Intent(context, GuardianForegroundService::class.java).apply {
                action = ACTION_START
            }
            try {
                context.startForegroundService(intent)
            } catch (_: Exception) {
                // 部分高版本安卓禁止从纯后台静默拉起前台服务，避免崩溃
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, GuardianForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
                _isRunning.value = false
            }
        }
    }
}
