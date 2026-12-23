package com.qingping.app.data

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import com.qingping.app.model.InstalledAppInfo

class InstalledAppResolver(context: Context) {

    private val appContext = context.applicationContext
    private val packageManager: PackageManager = appContext.packageManager
    private val nameCache = HashMap<String, String>()
    private val iconCache = LruCache<String, ImageBitmap>(120)

    fun resolveAppName(packageName: String): String {
        synchronized(nameCache) {
            nameCache[packageName]?.let { return it }
        }
        val label = try {
            val info = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(info).toString().takeIf { it.isNotBlank() }
                ?: packageName
        } catch (_: Exception) {
            packageName.substringAfterLast('.')
                .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                .ifBlank { packageName }
        }
        synchronized(nameCache) {
            nameCache[packageName] = label
        }
        return label
    }

    fun resolveAppIcon(packageName: String, sizePx: Int = 96): ImageBitmap? {
        iconCache.get(packageName)?.let { return it }
        val bitmap = try {
            val drawable = packageManager.getApplicationIcon(packageName)
            drawable.toBitmap(width = sizePx, height = sizePx).asImageBitmap()
        } catch (_: Exception) {
            null
        }
        if (bitmap != null) {
            iconCache.put(packageName, bitmap)
        }
        return bitmap
    }

    fun listLaunchableApps(includeSystem: Boolean = false): List<InstalledAppInfo> {
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = packageManager.queryIntentActivities(launcherIntent, 0)
        val selfPkg = appContext.packageName
        val seen = HashSet<String>()
        val result = ArrayList<InstalledAppInfo>()

        for (item in resolved) {
            val appInfo = item.activityInfo?.applicationInfo ?: continue
            val pkg = appInfo.packageName ?: continue
            if (pkg == selfPkg || !seen.add(pkg)) continue
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
            if (isSystem && !includeSystem) continue
            val label = item.loadLabel(packageManager).toString().takeIf { it.isNotBlank() }
                ?: resolveAppName(pkg)
            synchronized(nameCache) {
                nameCache[pkg] = label
            }
            result.add(
                InstalledAppInfo(
                    packageName = pkg,
                    appName = label,
                    isSystemApp = isSystem
                )
            )
        }
        return result.sortedWith(compareBy<InstalledAppInfo> { it.isSystemApp }.thenBy { it.appName.lowercase() })
    }

    fun resolveLauncherPackages(): Set<String> {
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return try {
            packageManager.queryIntentActivities(homeIntent, 0)
                .mapNotNull { it.activityInfo?.packageName }
                .toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }
}
