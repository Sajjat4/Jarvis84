package com.jarvis.assistant.browser

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DataSaverOn
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jarvis.assistant.R
import com.jarvis.assistant.automation.WebAutomationController
import com.jarvis.assistant.overlay.AutomationOverlay
import com.jarvis.assistant.service.BrowserAutomationService
import com.jarvis.assistant.ui.theme.JarvisComposeTheme
import com.jarvis.assistant.ui.theme.LocalJarvisGlass

/**
 * Dedicated Jetpack Compose Activity hosting JARVIS WebView Browser & Smart Automation System.
 * Toggles FLAG_SECURE automatically when SmartPasswordCard is visible so credentials never leak
 * into screen sharing or Android screenshots.
 */
class JarvisBrowserActivity : ComponentActivity() {

    private lateinit var controller: WebAutomationController
    private var activeWebView: JarvisWebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        controller = WebAutomationController.getInstance(applicationContext)
        handleIncomingIntent(intent)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (controller.uiState.value.passwordCard != null) {
                        controller.dismissSmartPasswordCardToManual()
                        return
                    }
                    val webView = activeWebView
                    if (webView != null && controller.navigateBackSafely(webView)) {
                        return
                    }
                    finish()
                }
            }
        )

        setContent {
            JarvisComposeTheme(context = applicationContext) {
                val uiState by controller.uiState.collectAsStateWithLifecycle()

                // Strictly block MediaProjection / Recents capture while SmartPasswordCard is displayed
                LaunchedEffect(uiState.passwordCard != null) {
                    if (uiState.passwordCard != null) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    }
                }

                JarvisBrowserScreen(
                    controller = controller,
                    onWebViewReady = { wv -> activeWebView = wv },
                    onNavigateBack = {
                        val wv = activeWebView
                        if (wv == null || !controller.navigateBackSafely(wv)) {
                            finish()
                        }
                    },
                    onCloseBrowser = {
                        controller.stopAutomation("Browser closed")
                        finish()
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        isForeground = true
        activeWebView?.let {
            it.onResume()
            it.resumeTimers()
        }
        BrowserAutomationService.clearHandoverAlert(applicationContext)
    }

    override fun onPause() {
        isForeground = false
        super.onPause()
        BrowserSessionManager.flushCookies()
    }

    override fun onDestroy() {
        activeWebView?.let { wv ->
            (wv.parent as? android.view.ViewGroup)?.removeView(wv)
            controller.onHostWindowDetached(wv)
            val keepForBg = controller.uiState.value.isAutomationActive ||
                controller.uiState.value.passwordCard != null ||
                controller.uiState.value.state == com.jarvis.assistant.automation.BrowserAutomationState.HANDOVER_REQUIRED
            if (isFinishing && !keepForBg) {
                controller.detachWebView(wv)
                wv.destroy()
            }
        }
        activeWebView = null
        super.onDestroy()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val rawUrl = intent.getStringExtra(EXTRA_URL)
            ?: intent.dataString
            ?: "https://www.google.com"
        val goal = intent.getStringExtra(EXTRA_GOAL).orEmpty()
        val autoStart = intent.getBooleanExtra(EXTRA_AUTO_START, false)

        if (autoStart) {
            controller.startAutomation(rawUrl, goal)
        } else if (controller.uiState.value.currentUrl.isBlank() || intent.hasExtra(EXTRA_URL)) {
            controller.navigateToUrl(rawUrl, autoStartAutomation = false)
        }
    }

    companion object {
        const val EXTRA_URL = "extra_browser_url"
        const val EXTRA_GOAL = "extra_browser_goal"
        const val EXTRA_AUTO_START = "extra_browser_auto_start"

        @Volatile
        var isForeground: Boolean = false
            private set

        fun start(
            context: Context,
            url: String = "https://www.google.com",
            goal: String = "",
            autoStart: Boolean = false
        ) {
            val intent = Intent(context, JarvisBrowserActivity::class.java).apply {
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_GOAL, goal)
                putExtra(EXTRA_AUTO_START, autoStart)
                if (context !is android.app.Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            context.startActivity(intent)
        }
    }
}

@Composable
private fun JarvisBrowserScreen(
    controller: WebAutomationController,
    onWebViewReady: (JarvisWebView) -> Unit,
    onNavigateBack: () -> Unit,
    onCloseBrowser: () -> Unit
) {
    val uiState by controller.uiState.collectAsStateWithLifecycle()
    val glass = LocalJarvisGlass.current
    val focusManager = LocalFocusManager.current

    var urlInput by remember(uiState.currentUrl) {
        mutableStateOf(uiState.currentUrl.ifBlank { "https://www.google.com" })
    }
    var renderRecoveryCounter by remember { mutableIntStateOf(0) }
    var webViewHolder by remember { mutableStateOf<JarvisWebView?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            webViewHolder?.let { wv ->
                (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                controller.onHostWindowDetached(wv)
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // Compact Top Browser & Automation Toolbar
        Surface(
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("browser_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.desc_back)
                        )
                    }

                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        singleLine = true,
                        placeholder = { Text(stringResource(R.string.browser_url_hint)) },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Go
                        ),
                        keyboardActions = KeyboardActions(
                            onGo = {
                                focusManager.clearFocus()
                                controller.navigateToUrl(urlInput, autoStartAutomation = uiState.isAutomationActive)
                            }
                        ),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("browser_url_input")
                    )

                    IconButton(
                        onClick = {
                            controller.toggleDataSaver(!uiState.dataSaverEnabled)
                        },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("browser_data_saver_button")
                    ) {
                        Icon(
                            imageVector = if (uiState.dataSaverEnabled) Icons.Rounded.Shield else Icons.Rounded.DataSaverOn,
                            contentDescription = stringResource(R.string.desc_toggle_data_saver),
                            tint = if (uiState.dataSaverEnabled) glass.correctAccent else glass.secondaryInk
                        )
                    }

                    IconButton(
                        onClick = {
                            focusManager.clearFocus()
                            if (uiState.isAutomationActive) {
                                webViewHolder?.reload()
                            } else {
                                controller.startAutomation(
                                    url = urlInput.ifBlank { uiState.currentUrl },
                                    goal = uiState.activeGoal
                                )
                            }
                        },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("browser_run_or_reload_button")
                    ) {
                        Icon(
                            imageVector = if (uiState.isAutomationActive) {
                                Icons.Rounded.Refresh
                            } else {
                                Icons.Rounded.PlayArrow
                            },
                            contentDescription = stringResource(
                                if (uiState.isAutomationActive) R.string.desc_reload_page
                                else R.string.desc_start_browser_automation
                            ),
                            tint = glass.accentCyan
                        )
                    }

                    IconButton(
                        onClick = onCloseBrowser,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("browser_close_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.close_dialog),
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }

                if (uiState.loadProgress in 1..99) {
                    LinearProgressIndicator(
                        progress = { uiState.loadProgress / 100f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp)
                    )
                }
            }
        }

        // Main WebView + Virtual Cursor & Smart Handover Overlay Stage
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            androidx.compose.runtime.key(renderRecoveryCounter) {
                AndroidView(
                    factory = {
                        controller.acquireHostWebView(
                            onRenderProcessRecovered = {
                                controller.resetPersistentWebViewOnCrash()
                                renderRecoveryCounter++
                            }
                        ).apply {
                            webViewHolder = this
                            onWebViewReady(this)
                            val initial = uiState.currentUrl.ifBlank { "https://www.google.com" }
                            if (url.isNullOrBlank() || url == "about:blank") {
                                loadUrl(initial)
                            }
                        }
                    },
                    update = { wv ->
                        webViewHolder = wv
                        onWebViewReady(wv)
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("jarvis_browser_webview")
                )
            }

            AutomationOverlay(
                uiState = uiState,
                onDoneHandover = { controller.onUserDoneWithHandover() },
                onPauseResume = {
                    if (uiState.isAutomationActive) {
                        controller.pauseForManualControl()
                    } else {
                        controller.resumeAutomation()
                    }
                },
                onStop = { controller.stopAutomation() },
                onRequestSavedCredential = {
                    val url = uiState.passwordCard?.origin ?: uiState.currentUrl
                    controller.credentialAutofillManager.getSavedCredentialIfExactOrigin(url)
                },
                onSubmitPasswordCard = { email, password, saveToVault, onError ->
                    controller.submitSmartPasswordCard(
                        email = email,
                        password = password,
                        saveToVault = saveToVault,
                        onError = onError
                    )
                },
                onDismissPasswordCard = {
                    controller.dismissSmartPasswordCardToManual()
                },
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}
