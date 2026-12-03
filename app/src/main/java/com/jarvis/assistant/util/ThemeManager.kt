package com.jarvis.assistant.util

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import androidx.core.view.WindowInsetsControllerCompat
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R

object ThemeManager {

    private val appliedActivityThemeSignatures = java.util.WeakHashMap<Activity, String>()

    fun isLight(colorInt: Int): Boolean {
        val r = Color.red(colorInt) / 255.0
        val g = Color.green(colorInt) / 255.0
        val b = Color.blue(colorInt) / 255.0
        val lum = 0.299 * r + 0.587 * g + 0.114 * b
        return lum > 0.55
    }

    fun getThemeBgColor(themeKey: String, customHex: String?): Int {
        return when (themeKey) {
            "dark" -> Color.BLACK
            "red" -> Color.parseColor("#0E0307")
            "sunset" -> Color.parseColor("#FFF0EA")
            "custom" -> try { Color.parseColor(customHex ?: "#000000") } catch (_: Exception) { Color.BLACK }
            else -> Color.parseColor("#EEF2F9")
        }
    }

    fun applyTheme(activity: Activity) {
        val prefs = try { JarvisApp.instance.preferences } catch (_: Exception) { null }
        val themeKey = prefs?.appTheme ?: "dark"
        val customHex = prefs?.customThemeColor ?: "#000000"
        val signature = if (themeKey == "custom") "$themeKey|$customHex" else themeKey
        if (appliedActivityThemeSignatures[activity] == signature) {
            return
        }
        appliedActivityThemeSignatures[activity] = signature

        val (themeRes, isLightStatusBar, bgColor) = when (themeKey) {
            "dark" -> Triple(R.style.Theme_JarvisAssistant_Dark, false, Color.BLACK)
            "red" -> Triple(R.style.Theme_JarvisAssistant_Red, false, Color.parseColor("#0E0307"))
            "sunset" -> Triple(R.style.Theme_JarvisAssistant_Sunset, true, Color.parseColor("#FFF0EA"))
            "custom" -> {
                val parsedColor = try { Color.parseColor(customHex) } catch (_: Exception) { Color.BLACK }
                val light = isLight(parsedColor)
                val res = if (light) R.style.Theme_JarvisAssistant_CustomLight else R.style.Theme_JarvisAssistant_CustomDark
                Triple(res, light, parsedColor)
            }
            else -> Triple(R.style.Theme_JarvisAssistant_Light, true, Color.parseColor("#EEF2F9"))
        }

        activity.setTheme(themeRes)
        activity.window.setBackgroundDrawable(ColorDrawable(bgColor))
        activity.window.decorView.setBackgroundColor(bgColor)
        activity.window.statusBarColor = bgColor
        activity.window.navigationBarColor = bgColor

        val controller = WindowInsetsControllerCompat(activity.window, activity.window.decorView)
        controller.isAppearanceLightStatusBars = isLightStatusBar
        controller.isAppearanceLightNavigationBars = isLightStatusBar

        try {
            activity.findViewById<View>(android.R.id.content)?.setBackgroundColor(bgColor)
        } catch (_: Exception) {}
        activity.window.decorView.post {
            try {
                activity.findViewById<View>(android.R.id.content)?.setBackgroundColor(bgColor)
            } catch (_: Exception) {}
        }
    }

    fun applyHomeObsidianSystemBars(activity: Activity) {
        activity.window.statusBarColor = Color.BLACK
        activity.window.navigationBarColor = Color.BLACK
        val controller = WindowInsetsControllerCompat(activity.window, activity.window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
    }

    fun applyThemeSystemBars(activity: Activity) {
        val prefs = try { JarvisApp.instance.preferences } catch (_: Exception) { null }
        val themeKey = prefs?.appTheme ?: "dark"
        val customHex = prefs?.customThemeColor ?: "#000000"
        val bgColor = getThemeBgColor(themeKey, customHex)
        val isLightBars = when (themeKey) {
            "dark", "red" -> false
            "sunset" -> true
            "custom" -> isLight(bgColor)
            else -> true
        }
        activity.window.statusBarColor = bgColor
        activity.window.navigationBarColor = bgColor
        val controller = WindowInsetsControllerCompat(activity.window, activity.window.decorView)
        controller.isAppearanceLightStatusBars = isLightBars
        controller.isAppearanceLightNavigationBars = isLightBars
    }

    private const val TAG_DYNAMIC_BG_COLOR = 0x4A564243

    fun applyDynamicBackground(view: View?) {
        view ?: return
        val prefs = try { JarvisApp.instance.preferences } catch (_: Exception) { null }
        val themeKey = prefs?.appTheme ?: "dark"
        val customHex = prefs?.customThemeColor ?: "#000000"
        val color = getThemeBgColor(themeKey, customHex)
        if (view.getTag(TAG_DYNAMIC_BG_COLOR) == color) {
            return
        }
        view.setTag(TAG_DYNAMIC_BG_COLOR, color)
        view.setBackgroundColor(color)
    }

    /**
     * Provides dynamic flowing multi-stop RGB gradient colors tied to the active theme.
     */
    fun getEdgeLightingColors(themeKey: String, customHex: String?): IntArray {
        return when (themeKey) {
            "dark" -> intArrayOf(
                Color.parseColor("#00F0FF"), // Electric Cyan
                Color.parseColor("#7928CA"), // Neon Violet
                Color.parseColor("#FF007F"), // Hot Pink
                Color.parseColor("#00E5FF")  // Cyan loop
            )
            "red" -> intArrayOf(
                Color.parseColor("#FF1744"), // Crimson Neon
                Color.parseColor("#FF5252"), // Bright Red
                Color.parseColor("#FF8A80"), // Light Coral
                Color.parseColor("#D50000")  // Deep Red
            )
            "sunset" -> intArrayOf(
                Color.parseColor("#FF5E3A"), // Coral Ember
                Color.parseColor("#FFAA00"), // Radiant Gold
                Color.parseColor("#FF2A6D"), // Rose Neon
                Color.parseColor("#FF7A00")  // Tangerine Glow
            )
            "custom" -> {
                val base = try { Color.parseColor(customHex ?: "#00E5FF") } catch (_: Exception) { Color.parseColor("#00E5FF") }
                val hsv = FloatArray(3)
                Color.colorToHSV(base, hsv)
                val c1 = base
                hsv[0] = (hsv[0] + 40f) % 360f
                val c2 = Color.HSVToColor(hsv)
                hsv[0] = (hsv[0] + 40f) % 360f
                val c3 = Color.HSVToColor(hsv)
                intArrayOf(c1, c2, c3, c1)
            }
            else -> intArrayOf(
                Color.parseColor("#2979FF"), // Royal Blue
                Color.parseColor("#00E5FF"), // Bright Cyan
                Color.parseColor("#651FFF"), // Deep Purple
                Color.parseColor("#00B0FF")  // Vivid Azure
            )
        }
    }
}
