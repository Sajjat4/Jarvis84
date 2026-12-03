package com.jarvis.assistant.ui.settings

import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.snackbar.Snackbar
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.audio.JarvisSoundEffects
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.data.model.GeminiConstants
import com.jarvis.assistant.data.preferences.GeminiApiKeyEntry
import com.jarvis.assistant.data.preferences.GeminiApiKeyManager
import com.jarvis.assistant.data.preferences.GeminiKeyStatus
import com.jarvis.assistant.databinding.ActivityApiConnectionBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

class ApiConnectionActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_LAUNCHED_FROM_MIC = "extra_launched_from_mic"
    }

    private lateinit var binding: ActivityApiConnectionBinding
    private val preferences by lazy { JarvisApp.instance.preferences }
    private val keyPool by lazy { GeminiApiKeyManager.getPool(preferences) }
    private var launchedFromMic: Boolean = false
    private val testHttpClient = com.jarvis.assistant.network.HttpClientProvider.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    override fun onCreate(savedInstanceState: Bundle?) {
        com.jarvis.assistant.util.ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        binding = ActivityApiConnectionBinding.inflate(layoutInflater)
        setContentView(binding.root)
        com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.root)

        launchedFromMic = intent?.getBooleanExtra(EXTRA_LAUNCHED_FROM_MIC, false) == true

        setupUI()
        loadCurrentPreferences()
        setupListeners()
        observeKeyPool()

        if (launchedFromMic && keyPool.getActiveKey().isBlank() && preferences.apiKey.isBlank()) {
            Snackbar.make(
                binding.root,
                "Paste & save a Gemini API key to activate the microphone",
                Snackbar.LENGTH_LONG
            ).show()
        }
    }

    private fun setupUI() {
        binding.btnBack.setOnClickListener {
            finish()
        }
        com.jarvis.assistant.ui.widget.ButterflyButtonEffect.attach(
            binding.btnAddToPool,
            style = com.jarvis.assistant.ui.widget.ButterflyButtonEffect.Style.HERO_CTA,
            cornerRadiusDp = 20f
        )
        com.jarvis.assistant.ui.widget.ButterflyButtonEffect.attach(
            binding.btnSaveConnection,
            style = com.jarvis.assistant.ui.widget.ButterflyButtonEffect.Style.HERO_CTA,
            cornerRadiusDp = 24f
        )
    }

    private fun loadCurrentPreferences() {
        binding.etApiKey.setText(preferences.apiKey)
        binding.etCustomEndpoint.setText(preferences.customEndpoint)
        refreshStatusBanner()

        val resolvedModel = GeminiConstants.resolveExactModel(preferences.aiModel)
        when (resolvedModel) {
            GeminiConstants.MODEL_2_5_FLASH_NATIVE_AUDIO_DEC -> binding.rbModelFlash20.isChecked = true
            GeminiConstants.MODEL_2_5_FLASH_NATIVE_AUDIO_SEP -> binding.rbModelFlash15.isChecked = true
            GeminiConstants.MODEL_2_0_FLASH_LIVE -> binding.rbModel20Live.isChecked = true
            GeminiConstants.MODEL_2_0_FLASH_EXP -> binding.rbModel20Exp.isChecked = true
            else -> binding.rbModelFlashThinking.isChecked = true
        }

        if (preferences.customEndpoint.isNotBlank()) {
            binding.tvEndpointSummary.text = "Active Endpoint: ${preferences.customEndpoint}"
        } else {
            binding.tvEndpointSummary.text = "wss://generativelanguage.googleapis.com • ${resolvedModel.removePrefix("models/")}"
        }
        renderKeyPool(keyPool.getKeys())
    }

    private fun refreshStatusBanner() {
        if (!preferences.canStoreApiKeySecurely) {
            binding.tvLiveStatus.text = "SECURE STORAGE UNAVAILABLE • USING FALLBACK"
            binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#EF4444"))
        } else if (preferences.apiKey.isNotBlank()) {
            val active = keyPool.getActiveEntry()
            val labelText = active?.label?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
            binding.tvLiveStatus.text = "KEY CONFIGURED$labelText • READY"
            binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#22C55E"))
        } else {
            binding.tvLiveStatus.text = "NO API KEY • ENTER KEY BELOW"
            binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#EAB308"))
        }
    }

    private fun setupListeners() {
        binding.btnPasteKey.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val item = clipboard.primaryClip?.getItemAt(0)
            val pasted = item?.text?.toString()?.trim() ?: ""
            if (pasted.isNotBlank()) {
                val keys = GeminiApiKeyManager.extractApiKeys(pasted)
                if (keys.size > 1) {
                    val customLabel = binding.etKeyLabel.text?.toString()?.trim().orEmpty()
                    val added = keyPool.addKeys(keys, customLabelPrefix = customLabel, activateFirstAdded = true)
                    if (added.isNotEmpty()) {
                        binding.etApiKey.setText(added.first().key)
                        binding.etKeyLabel.setText("")
                        JarvisSoundEffects.playKeySwitchSound()
                        animateStatusPulse()
                        refreshStatusBanner()
                        renderKeyPool(keyPool.getKeys())
                        JarvisConversationService.clearLiveError()
                        setResult(RESULT_OK)
                        if (JarvisConversationService.isSessionOn.value) {
                            JarvisConversationService.restartSession()
                        }
                        Snackbar.make(binding.root, "Pasted & added ${added.size} API keys to failover pool", Snackbar.LENGTH_LONG).show()
                    }
                } else {
                    binding.etApiKey.setText(keys.firstOrNull() ?: pasted)
                    Toast.makeText(this, "API Key pasted from clipboard", Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnClearKey.setOnClickListener {
            binding.etApiKey.setText("")
            binding.etKeyLabel.setText("")
        }

        binding.btnAddToPool.setOnClickListener {
            val enteredKey = binding.etApiKey.text?.toString()?.trim().orEmpty()
            val customLabel = binding.etKeyLabel.text?.toString()?.trim().orEmpty()
            if (enteredKey.isBlank()) {
                Snackbar.make(binding.root, "Paste or enter an API key first", Snackbar.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val parsedKeys = GeminiApiKeyManager.extractApiKeys(enteredKey)
            val addedEntries = keyPool.addKeys(parsedKeys, customLabelPrefix = customLabel, activateFirstAdded = true)
            if (addedEntries.isNotEmpty()) {
                binding.etApiKey.setText(addedEntries.first().key)
                binding.etKeyLabel.setText("")
                JarvisSoundEffects.playKeySwitchSound()
                animateStatusPulse()
                refreshStatusBanner()
                renderKeyPool(keyPool.getKeys())
                JarvisConversationService.clearLiveError()
                setResult(RESULT_OK)
                if (JarvisConversationService.isSessionOn.value) {
                    JarvisConversationService.restartSession()
                }
                val msg = if (addedEntries.size > 1) {
                    "Saved ${addedEntries.size} keys (${addedEntries.first().label} active)"
                } else {
                    val only = addedEntries.first()
                    "Saved & activated ${only.label} (${only.maskedKey()})"
                }
                Snackbar.make(binding.root, msg, Snackbar.LENGTH_LONG).show()
            }
        }

        binding.btnTestConnection.setOnClickListener {
            val enteredKey = binding.etApiKey.text?.toString()?.trim().orEmpty()
            val firstKey = GeminiApiKeyManager.extractApiKeys(enteredKey).firstOrNull().orEmpty()
            if (firstKey.isBlank()) {
                Snackbar.make(binding.root, "Please enter an API key first", Snackbar.LENGTH_LONG).show()
                return@setOnClickListener
            }
            testConnection(firstKey)
        }

        binding.btnSaveConnection.setOnClickListener {
            saveAndApply()
        }
    }

    private fun observeKeyPool() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    keyPool.entries.collect { entries ->
                        renderKeyPool(entries)
                        refreshStatusBanner()
                    }
                }
                launch {
                    while (isActive) {
                        delay(1000L)
                        val remaining = keyPool.earliestCooldownRemainingMs()
                        if (remaining != null) {
                            renderKeyPool(keyPool.getKeys())
                        }
                    }
                }
            }
        }
    }

    private fun renderKeyPool(entries: List<GeminiApiKeyEntry>) {
        val container = binding.llApiKeyPool
        container.removeAllViews()
        val healthyCount = entries.count { it.status == GeminiKeyStatus.HEALTHY }
        binding.tvPoolSummary.text = "${entries.size} keys · $healthyCount ready"

        if (entries.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "No API keys added yet. Paste a Gemini key above and tap + Add / Save Key."
                setTextColor(resolveThemeColor(R.attr.themeTextMuted, Color.parseColor("#94A3B8")))
                textSize = 12f
                setPadding(dp(4), dp(8), dp(4), dp(8))
            }
            container.addView(emptyTv)
            return
        }

        val now = System.currentTimeMillis()
        val accentColor = resolveThemeColor(R.attr.themeAccent, Color.parseColor("#38BDF8"))
        val primaryText = resolveThemeColor(R.attr.themeTextPrimary, Color.WHITE)
        val mutedText = resolveThemeColor(R.attr.themeTextMuted, Color.parseColor("#94A3B8"))

        entries.forEach { entry ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    setColor(if (entry.isActive) Color.argb(38, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor)) else Color.argb(24, 148, 163, 184))
                    setStroke(dp(if (entry.isActive) 1.5f else 1f), if (entry.isActive) accentColor else Color.argb(55, 148, 163, 184))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(10)
                }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val labelStack = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val titleTv = TextView(this).apply {
                text = if (entry.isActive) "★ ${entry.label} (ACTIVE)" else entry.label
                setTextColor(primaryText)
                textSize = 14f
                setTypeface(Typeface.DEFAULT_BOLD)
            }
            val maskTv = TextView(this).apply {
                text = entry.maskedKey()
                setTextColor(mutedText)
                textSize = 12f
            }
            labelStack.addView(titleTv)
            labelStack.addView(maskTv)

            val (statusText, statusColor) = when (entry.status) {
                GeminiKeyStatus.HEALTHY -> "HEALTHY" to Color.parseColor("#22C55E")
                GeminiKeyStatus.COOLDOWN -> {
                    val remSec = ((entry.cooldownUntilMs - now).coerceAtLeast(0L) / 1000L)
                    "COOLDOWN ${remSec}s" to Color.parseColor("#F59E0B")
                }
                GeminiKeyStatus.INVALID -> "INVALID" to Color.parseColor("#EF4444")
            }

            val badgeTv = TextView(this).apply {
                text = statusText
                setTextColor(statusColor)
                textSize = 11f
                setTypeface(Typeface.DEFAULT_BOLD)
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(8).toFloat()
                    setColor(Color.argb(32, Color.red(statusColor), Color.green(statusColor), Color.blue(statusColor)))
                }
            }

            topRow.addView(labelStack)
            topRow.addView(badgeTv)
            card.addView(topRow)

            if (entry.lastError.isNotBlank()) {
                val errTv = TextView(this).apply {
                    text = entry.lastError
                    setTextColor(Color.parseColor("#FCA5A5"))
                    textSize = 11f
                    setPadding(0, dp(4), 0, 0)
                }
                card.addView(errTv)
            }

            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }

            if (!entry.isActive) {
                val useBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = "Use"
                    textSize = 12f
                    isAllCaps = false
                    minimumHeight = dp(48)
                    setOnClickListener {
                        keyPool.selectKey(entry.id)
                        binding.etApiKey.setText(entry.key)
                        JarvisSoundEffects.playKeySwitchSound()
                        animateStatusPulse()
                        JarvisConversationService.clearLiveError()
                        if (JarvisConversationService.isSessionOn.value) {
                            JarvisConversationService.restartSession()
                        }
                        Toast.makeText(this@ApiConnectionActivity, "Switched to ${entry.label}", Toast.LENGTH_SHORT).show()
                    }
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                        marginEnd = dp(8)
                    }
                }
                btnRow.addView(useBtn)
            }

            val testBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Test"
                textSize = 12f
                isAllCaps = false
                minimumHeight = dp(48)
                setOnClickListener {
                    testPoolEntry(entry)
                }
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                    marginEnd = dp(8)
                }
            }
            btnRow.addView(testBtn)

            val deleteBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Remove"
                textSize = 12f
                isAllCaps = false
                minimumHeight = dp(48)
                setTextColor(Color.parseColor("#EF4444"))
                strokeColor = ColorStateList.valueOf(Color.argb(120, 239, 68, 68))
                setOnClickListener {
                    keyPool.removeKey(entry.id)
                    binding.etApiKey.setText(preferences.apiKey)
                    refreshStatusBanner()
                    renderKeyPool(keyPool.getKeys())
                }
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48))
            }
            btnRow.addView(deleteBtn)

            card.addView(btnRow)
            container.addView(card)
        }
    }

    private fun testPoolEntry(entry: GeminiApiKeyEntry) {
        lifecycleScope.launch {
            val result = verifyKeyRemote(entry.key)
            val code = result.second
            if (result.first) {
                keyPool.markKeyHealthy(entry.id)
                Snackbar.make(binding.root, "${entry.label} healthy! Ping ${code}ms", Snackbar.LENGTH_SHORT).show()
            } else if (code == 429) {
                keyPool.rotateOnError(entry.key, isInvalidKey = false, reason = "Quota limit HTTP 429")
                Snackbar.make(binding.root, "${entry.label} hit quota limit (429)", Snackbar.LENGTH_SHORT).show()
            } else if (code in listOf(400, 401, 403)) {
                keyPool.markKeyInvalid(entry.id, "Rejected HTTP $code")
                Snackbar.make(binding.root, "${entry.label} is invalid (HTTP $code)", Snackbar.LENGTH_SHORT).show()
            } else {
                Snackbar.make(binding.root, "${entry.label} probe error ($code)", Snackbar.LENGTH_SHORT).show()
            }
            renderKeyPool(keyPool.getKeys())
        }
    }

    private fun testConnection(apiKey: String) {
        binding.btnTestConnection.isEnabled = false
        binding.tvPingResult.text = "Testing ping..."
        binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#3B82F6"))

        lifecycleScope.launch {
            val result = verifyKeyRemote(apiKey)
            binding.btnTestConnection.isEnabled = true
            if (result.first) {
                val ping = result.second
                keyPool.markKeyHealthy(apiKey)
                binding.tvPingResult.text = "Ping: ${ping}ms • Valid"
                binding.tvLiveStatus.text = "CONNECTED • HANDSHAKE OK"
                binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#22C55E"))
                Snackbar.make(binding.root, "Connection verified! Ping: ${ping}ms", Snackbar.LENGTH_LONG).show()
            } else {
                val code = result.second
                if (code == 429) {
                    keyPool.rotateOnError(apiKey, isInvalidKey = false, reason = "HTTP 429 Quota Limit")
                } else if (code in listOf(400, 401, 403)) {
                    keyPool.markKeyInvalid(apiKey, "HTTP $code")
                }
                binding.tvPingResult.text = if (code == -1) "Gemini Endpoint Timeout" else "HTTP $code Error"
                binding.tvLiveStatus.text = when {
                    code == -1 -> "TIMEOUT • CHECK ENDPOINT OR RETRY"
                    code == 429 -> "QUOTA OR RATE LIMIT (429)"
                    code in listOf(400, 401, 403) -> "FAILED • INVALID API KEY"
                    else -> "SERVICE ERROR (HTTP $code)"
                }
                binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#EF4444"))
                Snackbar.make(
                    binding.root,
                    if (code == -1) "Timed out reaching Gemini server." else "Connection failed (HTTP $code).",
                    Snackbar.LENGTH_LONG
                ).show()
            }
            renderKeyPool(keyPool.getKeys())
        }
    }

    private suspend fun verifyKeyRemote(apiKey: String): Pair<Boolean, Int> = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        try {
            val url = "https://generativelanguage.googleapis.com/v1beta/models?key=$apiKey"
            val request = Request.Builder().url(url).build()
            testHttpClient.newCall(request).execute().use { response ->
                val duration = (System.currentTimeMillis() - startTime).toInt()
                if (response.isSuccessful) {
                    Pair(true, duration)
                } else {
                    Pair(false, response.code)
                }
            }
        } catch (_: Exception) {
            Pair(false, -1)
        }
    }

    private fun animateStatusPulse() {
        binding.viewStatusDot.animate().cancel()
        binding.viewStatusDot.scaleX = 1.6f
        binding.viewStatusDot.scaleY = 1.6f
        binding.viewStatusDot.animate().scaleX(1f).scaleY(1f).setDuration(320L).start()
    }

    private fun saveAndApply() {
        val key = binding.etApiKey.text?.toString()?.trim() ?: ""
        val customLabel = binding.etKeyLabel.text?.toString()?.trim().orEmpty()
        val customEp = binding.etCustomEndpoint.text?.toString()?.trim() ?: ""

        val selectedModel = when (binding.rgModelGroup.checkedRadioButtonId) {
            binding.rbModelFlash20.id -> GeminiConstants.MODEL_2_5_FLASH_NATIVE_AUDIO_DEC
            binding.rbModelFlash15.id -> GeminiConstants.MODEL_2_5_FLASH_NATIVE_AUDIO_SEP
            binding.rbModel20Live.id -> GeminiConstants.MODEL_2_0_FLASH_LIVE
            binding.rbModel20Exp.id -> GeminiConstants.MODEL_2_0_FLASH_EXP
            else -> GeminiConstants.MODEL_3_1_FLASH
        }

        binding.btnSaveConnection.isEnabled = false
        lifecycleScope.launch {
            val saveError: IllegalStateException? = withContext(Dispatchers.IO) {
                try {
                    if (key.isNotBlank()) {
                        val parsedKeys = GeminiApiKeyManager.extractApiKeys(key)
                        keyPool.addKeys(parsedKeys, customLabelPrefix = customLabel, activateFirstAdded = true)
                    } else {
                        preferences.apiKey = ""
                    }
                    preferences.aiModel = selectedModel
                    preferences.customEndpoint = customEp
                    null
                } catch (e: IllegalStateException) {
                    e
                }
            }
            if (saveError != null) {
                binding.btnSaveConnection.isEnabled = true
                Snackbar.make(binding.root, saveError.message ?: "Secure key storage is unavailable.", Snackbar.LENGTH_LONG).show()
                return@launch
            }
            JarvisConversationService.clearLiveError()
            if (keyPool.getActiveKey().isNotBlank() || preferences.apiKey.isNotBlank()) {
                setResult(RESULT_OK)
            }
            if (JarvisConversationService.isSessionOn.value) {
                JarvisConversationService.restartSession(180L)
            }
            Toast.makeText(this@ApiConnectionActivity, "Saved • Model: ${selectedModel.removePrefix("models/")}", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun resolveThemeColor(attr: Int, fallback: Int): Int {
        val tv = TypedValue()
        return if (theme.resolveAttribute(attr, tv, true) && tv.data != 0) tv.data else fallback
    }

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
