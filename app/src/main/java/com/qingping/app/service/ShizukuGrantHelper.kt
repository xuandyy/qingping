package com.qingping.app.service

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import com.qingping.app.BuildConfig
import com.qingping.app.model.ShizukuAvailability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku

object ShizukuGrantHelper {

    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val SHIZUKU_REQUEST_CODE = 10086

    private const val BIND_TIMEOUT_MS = 8_000L

    fun inspectAvailability(context: Context): ShizukuAvailability {
        if (!isShizukuInstalled(context)) {
            return ShizukuAvailability.NOT_INSTALLED
        }
        return try {
            if (!Shizuku.pingBinder() || Shizuku.isPreV11()) {
                ShizukuAvailability.NOT_RUNNING
            } else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                ShizukuAvailability.READY
            } else {
                ShizukuAvailability.NEED_PERMISSION
            }
        } catch (_: Throwable) {
            ShizukuAvailability.NOT_RUNNING
        }
    }

    fun requestShizukuPermission(): Boolean {
        return try {
            if (!Shizuku.pingBinder() || Shizuku.isPreV11()) {
                false
            } else {
                Shizuku.requestPermission(SHIZUKU_REQUEST_CODE)
                true
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun registerLifecycleCallbacks(
        onBinderChanged: () -> Unit,
        onPermissionResult: (granted: Boolean) -> Unit
    ): () -> Unit {
        val receivedListener = Shizuku.OnBinderReceivedListener {
            try {
                onBinderChanged()
            } catch (_: Throwable) {
            }
        }
        val deadListener = Shizuku.OnBinderDeadListener {
            try {
                onBinderChanged()
            } catch (_: Throwable) {
            }
        }
        val permissionListener =
            Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
                if (requestCode == SHIZUKU_REQUEST_CODE) {
                    try {
                        onPermissionResult(grantResult == PackageManager.PERMISSION_GRANTED)
                    } catch (_: Throwable) {
                    }
                }
            }

        try {
            Shizuku.addBinderReceivedListener(receivedListener)
            Shizuku.addBinderDeadListener(deadListener)
            Shizuku.addRequestPermissionResultListener(permissionListener)
        } catch (_: Throwable) {
        }

        return {
            try {
                Shizuku.removeBinderReceivedListener(receivedListener)
            } catch (_: Throwable) {
            }
            try {
                Shizuku.removeBinderDeadListener(deadListener)
            } catch (_: Throwable) {
            }
            try {
                Shizuku.removeRequestPermissionResultListener(permissionListener)
            } catch (_: Throwable) {
            }
        }
    }

    suspend fun grantWriteSecureSettingsViaShizuku(context: Context): Result<Unit> {
        val appContext = context.applicationContext
        if (AccessibilitySelfHealer.hasWriteSecureSettings(appContext)) {
            return Result.success(Unit)
        }

        val binderReady = try {
            Shizuku.pingBinder() && !Shizuku.isPreV11()
        } catch (_: Throwable) {
            false
        }
        if (!binderReady) {
            return Result.failure(IllegalStateException("Shizuku 服务未运行或版本不受支持"))
        }

        val permissionGranted = try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
        if (!permissionGranted) {
            return Result.failure(IllegalStateException("尚未授予 Shizuku 访问权限"))
        }

        val args = Shizuku.UserServiceArgs(
            ComponentName(appContext.packageName, ShizukuGrantUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("grant")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        val connectedService = CompletableDeferred<IShizukuGrantService>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder != null && binder.pingBinder()) {
                    val service = IShizukuGrantService.Stub.asInterface(binder)
                    if (service != null) {
                        connectedService.complete(service)
                        return
                    }
                }
                connectedService.completeExceptionally(
                    IllegalStateException("Shizuku 授权服务连接无效")
                )
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (!connectedService.isCompleted) {
                    connectedService.completeExceptionally(
                        IllegalStateException("Shizuku 授权服务连接已断开")
                    )
                }
            }
        }

        var bound = false
        return try {
            Shizuku.bindUserService(args, connection)
            bound = true

            val service = withTimeout(BIND_TIMEOUT_MS) {
                connectedService.await()
            }

            val exitCode = withContext(Dispatchers.IO) {
                service.grantWriteSecureSettings(appContext.packageName)
            }

            var granted = AccessibilitySelfHealer.hasWriteSecureSettings(appContext)
            if (!granted && exitCode == 0) {
                delay(120L)
                granted = AccessibilitySelfHealer.hasWriteSecureSettings(appContext)
            }

            if (granted) {
                Result.success(Unit)
            } else {
                Result.failure(
                    IllegalStateException(
                        "授权命令已执行（退出码 $exitCode），但系统未授予权限，请确认 Shizuku 正常或改用 ADB 授权"
                    )
                )
            }
        } catch (e: TimeoutCancellationException) {
            if (AccessibilitySelfHealer.hasWriteSecureSettings(appContext)) {
                Result.success(Unit)
            } else {
                Result.failure(
                    IllegalStateException("等待 Shizuku 授权服务超时，请确认 Shizuku 正在运行", e)
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (AccessibilitySelfHealer.hasWriteSecureSettings(appContext)) {
                Result.success(Unit)
            } else {
                val message = e.message?.takeIf { it.isNotBlank() }
                    ?: "Shizuku 授权失败（${e.javaClass.simpleName}）"
                Result.failure(IllegalStateException(message, e))
            }
        } finally {
            if (bound) {
                runCatching { Shizuku.unbindUserService(args, connection, true) }
            }
        }
    }

    private fun isShizukuInstalled(context: Context): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    SHIZUKU_PACKAGE,
                    PackageManager.PackageInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }
}
