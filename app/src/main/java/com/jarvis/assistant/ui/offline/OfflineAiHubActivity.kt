package com.jarvis.assistant.ui.offline

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.jarvis.assistant.offline.OfflineBrainRouter
import com.jarvis.assistant.offline.OfflineModelRepository
import com.jarvis.assistant.ui.theme.JarvisComposeTheme

class OfflineAiHubActivity : ComponentActivity() {

    private val pickLocalAssetLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}
            OfflineModelRepository.importLocalUri(
                context = this,
                uri = uri,
                scope = lifecycleScope
            ) { result ->
                runOnUiThread {
                    result.onSuccess { asset ->
                        Toast.makeText(
                            this,
                            "ইমপোর্ট সম্পন্ন: ${asset.title}",
                            Toast.LENGTH_LONG
                        ).show()
                    }.onFailure { err ->
                        Toast.makeText(
                            this,
                            err.message ?: "ফাইল ইমপোর্ট করা যায়নি",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private val requestNotificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* non-blocking: background FGS download continues either way */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!granted) {
                requestNotificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        OfflineModelRepository.reloadFromStorage(this)
        OfflineBrainRouter.refreshStatus(this)

        setContent {
            JarvisComposeTheme(context = this) {
                OfflineAiHubScreen(
                    onBack = { finish() },
                    onImportLocalFile = {
                        pickLocalAssetLauncher.launch(arrayOf("*/*"))
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        OfflineModelRepository.reloadFromStorage(this)
        OfflineBrainRouter.refreshStatus(this)
    }

    companion object {
        fun start(context: Context) {
            val intent = Intent(context, OfflineAiHubActivity::class.java).apply {
                if (context !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(intent)
        }
    }
}
