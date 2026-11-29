package com.cloudorz.openmonitor.core.data.datasource

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.core.graphics.createBitmap
import android.graphics.drawable.BitmapDrawable
import android.util.LruCache
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AppInfoResolver @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val pm: PackageManager = context.packageManager
    private val labelCache = LruCache<String, String>(200)
    private val iconCache = LruCache<String, Bitmap>(120)
    private val systemAppCache = LruCache<String, Boolean>(200)
    private val notFound = "\u0000"
    // Packages whose icon lookup failed (NameNotFound). Without this, a missing
    // icon is never cached, so every resolveIcon() for it re-hits PackageManager
    // — and on the battery per-app breakdown that's once per aggregate per tick.
    private val iconMissCache = LruCache<String, Boolean>(200)

    // Label is locale-sensitive (i18n-aware apps return different strings
    // per Locale), so key the cache by "$pkg@$locale" — when the user
    // changes system language, the old entries stop being queried and
    // age out via LRU, no listener needed.
    private fun labelKey(packageName: String): String =
        "$packageName@${Locale.getDefault().toLanguageTag()}"

    fun resolveLabel(packageName: String): String {
        val key = labelKey(packageName)
        val cached = labelCache.get(key)
        if (cached != null) return if (cached == notFound) "" else cached
        return try {
            val info = pm.getApplicationInfo(packageName, 0)
            val label = pm.getApplicationLabel(info).toString()
            labelCache.put(key, label)
            label
        } catch (_: PackageManager.NameNotFoundException) {
            labelCache.put(key, notFound)
            ""
        }
    }

    fun resolveIcon(packageName: String): Bitmap? {
        iconCache.get(packageName)?.let { return it }
        // Check if we already know this package has no icon
        if (iconMissCache.get(packageName) == true) return null
        return try {
            val info = pm.getApplicationInfo(packageName, 0)
            val drawable = pm.getApplicationIcon(info)
            val bitmap = if (drawable is BitmapDrawable && drawable.bitmap.width >= ICON_RENDER_PX) {
                drawable.bitmap
            } else {
                // Render at xxxhdpi (192px) for crisp display at any size
                val bmp = createBitmap(ICON_RENDER_PX, ICON_RENDER_PX, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                drawable.setBounds(0, 0, ICON_RENDER_PX, ICON_RENDER_PX)
                drawable.draw(canvas)
                bmp
            }
            iconCache.put(packageName, bitmap)
            bitmap
        } catch (_: PackageManager.NameNotFoundException) {
            iconMissCache.put(packageName, true)
            null
        }
    }

    companion object {
        /** Render icons at xxxhdpi equivalent for maximum clarity. */
        private const val ICON_RENDER_PX = 192
    }

    fun isSystemApp(packageName: String): Boolean {
        systemAppCache.get(packageName)?.let { return it }
        return try {
            val info = pm.getApplicationInfo(packageName, 0)
            val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            systemAppCache.put(packageName, isSystem)
            isSystem
        } catch (_: PackageManager.NameNotFoundException) {
            systemAppCache.put(packageName, false)
            false
        }
    }

    fun isInstalled(packageName: String): Boolean {
        return try {
            pm.getApplicationInfo(packageName, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }
}
