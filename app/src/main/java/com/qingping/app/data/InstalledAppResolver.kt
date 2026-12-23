package com.qingping.app.data

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.LruCache
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import com.qingping.app.model.InstalledAppInfo
import java.util.Collections

class InstalledAppResolver(context: Context) {

    private val appContext = context.applicationContext
    private val packageManager: PackageManager = appContext.packageManager
    private val nameCache = HashMap<String, String>()
    private val iconCache = LruCache<String, ImageBitmap>(180)
    private val missingIcons: MutableSet<String> = Collections.synchronizedSet(HashSet())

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

    fun getCachedIcon(packageName: String): ImageBitmap? = iconCache.get(packageName)

    fun resolveAppIcon(packageName: String, maxSizePx: Int = 144): ImageBitmap? {
        iconCache.get(packageName)?.let { return it }
        if (packageName in missingIcons) return null

        val bitmap = try {
            val drawable = packageManager.getApplicationIcon(packageName)
            val intrinsicW = drawable.intrinsicWidth
            val intrinsicH = drawable.intrinsicHeight
            val (w, h) = if (intrinsicW > 0 && intrinsicH > 0) {
                if (intrinsicW >= intrinsicH) {
                    maxSizePx to (maxSizePx * intrinsicH / intrinsicW).coerceAtLeast(1)
                } else {
                    (maxSizePx * intrinsicW / intrinsicH).coerceAtLeast(1) to maxSizePx
                }
            } else {
                maxSizePx to maxSizePx
            }
            drawable.toBitmap(width = w, height = h).asImageBitmap()
        } catch (_: Exception) {
            missingIcons.add(packageName)
            null
        }
        if (bitmap != null) {
            iconCache.put(packageName, bitmap)
        }
        return bitmap
    }

    fun listLaunchableApps(includeSystem: Boolean = true): List<InstalledAppInfo> {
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

    /** Only OS-provided components registered as image/document pickers, not every gallery app. */
    fun resolveSystemPickers(): Set<android.content.ComponentName> {
        val intents = mutableListOf(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE))
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            intents += Intent(android.provider.MediaStore.ACTION_PICK_IMAGES).setType("image/*")
        }
        return intents.flatMap { intent ->
            packageManager.queryIntentActivities(intent, PackageManager.MATCH_SYSTEM_ONLY)
                .mapNotNull { it.activityInfo }.flatMap { info ->
                    listOfNotNull(info.name, info.targetActivity).map { android.content.ComponentName(info.packageName, it) }
                }
        }.toSet()
    }

    fun resolveEnabledImePackages(): Set<String> {
        return try {
            val imm = appContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.enabledInputMethodList?.mapNotNull { it.packageName }?.toSet() ?: emptySet()
        } catch (_: Exception) {
            emptySet()
        }
    }
}
