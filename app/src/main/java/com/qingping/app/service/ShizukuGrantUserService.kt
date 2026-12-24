package com.qingping.app.service

import androidx.annotation.Keep
import java.util.concurrent.TimeUnit

@Keep
class ShizukuGrantUserService : IShizukuGrantService.Stub() {

    override fun destroy() {
        System.exit(0)
    }

    override fun grantWriteSecureSettings(packageName: String?): Int {
        // 严格白名单校验：仅允许为清屏自身授予 WRITE_SECURE_SETTINGS，不做通用命令执行
        if (packageName != ALLOWED_PACKAGE) {
            return -2
        }

        val pmCode = runFixedCommand(
            listOf("pm", "grant", ALLOWED_PACKAGE, PERMISSION_WRITE_SECURE_SETTINGS)
        )
        if (pmCode == 0) {
            return 0
        }

        return runFixedCommand(
            listOf("cmd", "package", "grant", ALLOWED_PACKAGE, PERMISSION_WRITE_SECURE_SETTINGS)
        )
    }

    private fun runFixedCommand(command: List<String>): Int {
        var process: Process? = null
        return try {
            process = ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()
            val inputStream = process.inputStream
            val drainThread = Thread {
                try {
                    inputStream.use { stream ->
                        val buffer = ByteArray(1024)
                        while (stream.read(buffer) != -1) {
                            // 排空输出流防止子进程阻塞，不写日志不落盘
                        }
                    }
                } catch (_: Throwable) {
                }
            }.apply {
                isDaemon = true
                start()
            }

            val finished = process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                drainThread.join(200L)
                -3
            } else {
                drainThread.join(500L)
                process.exitValue()
            }
        } catch (_: Throwable) {
            process?.destroyForcibly()
            -1
        }
    }

    companion object {
        private const val ALLOWED_PACKAGE = "com.qingping.app"
        private const val PERMISSION_WRITE_SECURE_SETTINGS =
            "android.permission.WRITE_SECURE_SETTINGS"
        private const val COMMAND_TIMEOUT_SECONDS = 5L
    }
}
