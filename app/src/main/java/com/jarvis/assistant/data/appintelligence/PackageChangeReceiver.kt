package com.jarvis.assistant.data.appintelligence

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.jarvis.assistant.JarvisApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Keeps InstalledAppRegistry synchronized in real time when apps are installed, updated, or removed.
 */
class PackageChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val action = intent?.action ?: return
        val pkg = intent.data?.schemeSpecificPart?.takeIf { it.isNotBlank() } ?: return
        val registry = try {
            JarvisApp.instance.installedAppRegistry
        } catch (_: Exception) {
            null
        } ?: return

        val appContext = context?.applicationContext
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (action) {
                    Intent.ACTION_PACKAGE_ADDED,
                    Intent.ACTION_PACKAGE_REPLACED,
                    Intent.ACTION_PACKAGE_CHANGED -> {
                        registry.onPackageInstalledOrUpdated(pkg)
                        if (appContext != null) {
                            com.jarvis.assistant.util.AppLauncher.warmUpCache(appContext, force = true)
                        }
                    }
                    Intent.ACTION_PACKAGE_REMOVED -> {
                        val replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
                        if (!replacing) {
                            registry.onPackageRemoved(pkg)
                            if (appContext != null) {
                                com.jarvis.assistant.util.AppLauncher.warmUpCache(appContext, force = true)
                            }
                        }
                    }
                }
            } finally {
                try { pendingResult.finish() } catch (_: Exception) {}
            }
        }
    }
}
