package com.jarvis.assistant.ui.video

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.jarvis.assistant.automation.video.motion.ai.ModelFilterMode
import com.jarvis.assistant.automation.video.motion.ai.MotionAiProvider
import com.jarvis.assistant.automation.video.motion.ai.MotionGraphicsAIManager
import com.jarvis.assistant.automation.video.motion.ai.OpenRouterConfig
import com.jarvis.assistant.automation.video.motion.ai.OpenRouterModelInfo
import com.jarvis.assistant.automation.video.motion.ai.ProviderApiKeyEntry
import com.jarvis.assistant.automation.video.motion.ai.ProviderKeyStatus
import com.jarvis.assistant.databinding.ActivityVideoCreationStudioBinding
import com.jarvis.assistant.databinding.ItemOpenrouterModelBinding
import kotlinx.coroutines.launch

/**
 * Multi-Operator & Multi-Key AI Settings Controller inside Motion Studio ("AI & Keys").
 * Supports Apiqik (https://api.apiqik.com/v1), TokenHarbor (https://tokenharbor.ai/v1),
 * OpenRouter, Gemini Direct, and Groq with independent encrypted key pools, base URLs,
 * live model discovery (including deepseek-v4.1-plus, fable-5, gemini-4-argon & free tiers),
 * and strict manual Primary Operator locking.
 */
class OpenRouterSettingsController(
    private val context: Context,
    private val binding: ActivityVideoCreationStudioBinding,
    private val aiManager: MotionGraphicsAIManager,
    private val scope: LifecycleCoroutineScope,
    private val onStatusUpdated: () -> Unit
) {
    private var inspectedProvider: MotionAiProvider = aiManager.config.primaryProvider
    private var currentFilterMode = ModelFilterMode.ALL
    private var currentQuery = ""
    private var suppressAutoSelectToggle = false

    private val modelAdapter = OpenRouterModelAdapter { selected ->
        aiManager.config.setSelectedModelId(inspectedProvider, selected.id)
        aiManager.config.setAutoSelectModel(inspectedProvider, false)
        suppressAutoSelectToggle = true
        binding.swOrAutoSelect.isChecked = false
        suppressAutoSelectToggle = false
        refreshModelsUi()
        refreshUsageTelemetry()
        onStatusUpdated()
        Toast.makeText(context, "Locked ${inspectedProvider.shortLabel}: ${selected.name}", Toast.LENGTH_SHORT).show()
    }

    fun init() {
        inspectedProvider = aiManager.config.primaryProvider
        binding.rvOpenRouterModels.layoutManager = LinearLayoutManager(context)
        binding.rvOpenRouterModels.adapter = modelAdapter

        selectProviderChip(inspectedProvider)
        bindProviderUi()

        binding.chipGroupAiProvider.setOnCheckedStateChangeListener { _, checkedIds ->
            val next = when (checkedIds.firstOrNull()) {
                binding.chipProvApiqik.id -> MotionAiProvider.APIQIK
                binding.chipProvTokenHarbor.id -> MotionAiProvider.TOKENHARBOR
                binding.chipProvGemini.id -> MotionAiProvider.GEMINI
                binding.chipProvGroq.id -> MotionAiProvider.GROQ
                else -> MotionAiProvider.OPENROUTER
            }
            if (next != inspectedProvider) {
                inspectedProvider = next
                binding.etOrApiKey.setText("")
                binding.etProviderKeyLabel.setText("")
                bindProviderUi()
            }
        }

        binding.btnSetPrimaryOperator.setOnClickListener {
            aiManager.config.primaryProvider = inspectedProvider
            bindProviderUi()
            onStatusUpdated()
            Toast.makeText(
                context,
                "Primary Operator locked to ${inspectedProvider.displayName}",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnSaveProviderUrl.setOnClickListener {
            val typedUrl = binding.etProviderBaseUrl.text?.toString()?.trim().orEmpty()
            val effectiveUrl = typedUrl.ifBlank { inspectedProvider.defaultBaseUrl }
            aiManager.config.setBaseUrl(inspectedProvider, effectiveUrl)
            binding.etProviderBaseUrl.setText(aiManager.config.getBaseUrl(inspectedProvider))
            Toast.makeText(context, "Saved ${inspectedProvider.shortLabel} URL", Toast.LENGTH_SHORT).show()
            bindProviderUi()
            onStatusUpdated()
        }

        binding.btnOrPasteKey.setOnClickListener {
            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clipText = cb?.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
            if (clipText.isNotBlank()) {
                val extracted = OpenRouterConfig.extractApiKeys(clipText)
                if (extracted.size > 1) {
                    val label = binding.etProviderKeyLabel.text?.toString()?.trim().orEmpty()
                    val added = aiManager.config.addKeys(inspectedProvider, clipText, label, activateFirstAdded = true)
                    if (added.isNotEmpty()) {
                        autoPromoteIfPrimaryEmpty(inspectedProvider)
                        binding.etOrApiKey.setText("")
                        binding.etProviderKeyLabel.setText("")
                        bindProviderUi()
                        onStatusUpdated()
                        Toast.makeText(context, "Pasted & saved ${added.size} keys to ${inspectedProvider.shortLabel} pool", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    binding.etOrApiKey.setText(extracted.firstOrNull() ?: clipText)
                }
            } else {
                Toast.makeText(context, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnOrSaveKey.setOnClickListener {
            saveUrlFieldSilently()
            val raw = binding.etOrApiKey.text?.toString()?.trim().orEmpty()
            if (raw.isBlank()) {
                Toast.makeText(context, "Enter one or more ${inspectedProvider.shortLabel} API keys first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val label = binding.etProviderKeyLabel.text?.toString()?.trim().orEmpty()
            val added = aiManager.config.addKeys(inspectedProvider, raw, label, activateFirstAdded = true)
            if (added.isNotEmpty()) {
                autoPromoteIfPrimaryEmpty(inspectedProvider)
                binding.etOrApiKey.setText("")
                binding.etProviderKeyLabel.setText("")
                bindProviderUi()
                onStatusUpdated()
                Toast.makeText(
                    context,
                    "Added ${added.size} key(s) to ${inspectedProvider.shortLabel} pool",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                Toast.makeText(context, "Encrypted storage unavailable", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnOrClearKey.setOnClickListener {
            aiManager.config.clearKeys(inspectedProvider)
            binding.etOrApiKey.setText("")
            binding.etProviderKeyLabel.setText("")
            bindProviderUi()
            onStatusUpdated()
            Toast.makeText(context, "Cleared all ${inspectedProvider.shortLabel} keys", Toast.LENGTH_SHORT).show()
        }

        binding.btnOrTestConnection.setOnClickListener {
            saveUrlFieldSilently()
            val provider = inspectedProvider
            val typed = binding.etOrApiKey.text?.toString()?.trim().takeIf { !it.isNullOrBlank() }
                ?.let { OpenRouterConfig.extractApiKeys(it).firstOrNull() ?: it }
            binding.tvOrConnectionStatus.text = "Testing ${provider.displayName} connection..."
            scope.launch {
                val res = aiManager.client.testConnection(typed, provider)
                binding.tvOrConnectionStatus.text = res.message
                if (res.success && typed != null) {
                    val label = binding.etProviderKeyLabel.text?.toString()?.trim().orEmpty()
                    aiManager.config.addKeys(provider, typed, label, activateFirstAdded = true)
                    autoPromoteIfPrimaryEmpty(provider)
                    binding.etOrApiKey.setText("")
                    binding.etProviderKeyLabel.setText("")
                }
                bindProviderUi()
                onStatusUpdated()
            }
        }

        binding.btnOrRefreshModels.setOnClickListener {
            saveUrlFieldSilently()
            val provider = inspectedProvider
            val typed = binding.etOrApiKey.text?.toString()?.trim().takeIf { !it.isNullOrBlank() }
                ?.let { OpenRouterConfig.extractApiKeys(it).firstOrNull() ?: it }
            binding.tvOrConnectionStatus.text = "Fetching all live models from ${provider.displayName}..."
            scope.launch {
                val res = aiManager.modelRepository.refreshModels(overrideKey = typed, provider = provider)
                res.onSuccess { list ->
                    val freeCount = list.count { it.isFree }
                    val freeLabel = if (freeCount > 0) " ($freeCount free)" else ""
                    binding.tvOrConnectionStatus.text = "Synced ${list.size} models$freeLabel from ${provider.shortLabel}"
                    if (typed != null) {
                        val label = binding.etProviderKeyLabel.text?.toString()?.trim().orEmpty()
                        aiManager.config.addKeys(provider, typed, label, activateFirstAdded = true)
                        autoPromoteIfPrimaryEmpty(provider)
                        binding.etOrApiKey.setText("")
                        binding.etProviderKeyLabel.setText("")
                    }
                    bindProviderUi()
                    onStatusUpdated()
                }.onFailure { err ->
                    binding.tvOrConnectionStatus.text = "${provider.shortLabel} sync failed: ${err.message}"
                }
            }
        }

        binding.btnOrApplyCustomModel.setOnClickListener {
            val customId = binding.etOrCustomModelId.text?.toString()?.trim().orEmpty()
            if (customId.isBlank()) {
                Toast.makeText(
                    context,
                    "Enter any exact model ID (e.g. deepseek-v4.1-plus, fable-5, gemini-4-argon)",
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            aiManager.config.setSelectedModelId(inspectedProvider, customId)
            aiManager.config.setAutoSelectModel(inspectedProvider, false)
            suppressAutoSelectToggle = true
            binding.swOrAutoSelect.isChecked = false
            suppressAutoSelectToggle = false
            refreshModelsUi()
            refreshUsageTelemetry()
            onStatusUpdated()
            Toast.makeText(context, "Locked ${inspectedProvider.shortLabel} model: $customId", Toast.LENGTH_SHORT).show()
        }

        binding.swOrAutoSelect.setOnCheckedChangeListener { _, isChecked ->
            if (suppressAutoSelectToggle) return@setOnCheckedChangeListener
            aiManager.config.setAutoSelectModel(inspectedProvider, isChecked)
            refreshModelsUi()
            refreshUsageTelemetry()
            onStatusUpdated()
        }

        binding.etOrModelSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                currentQuery = s?.toString().orEmpty()
                refreshModelsUi()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.chipGroupOrFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull()
            currentFilterMode = when (id) {
                binding.chipOrFree.id -> ModelFilterMode.FREE_ONLY
                binding.chipOrJson.id -> ModelFilterMode.JSON_STRUCTURED
                binding.chipOrVision.id -> ModelFilterMode.VISION_MULTIMODAL
                else -> ModelFilterMode.ALL
            }
            refreshModelsUi()
        }
    }

    private fun autoPromoteIfPrimaryEmpty(savedProvider: MotionAiProvider) {
        val currentPrimary = aiManager.config.primaryProvider
        if (!aiManager.config.hasApiKey(currentPrimary)) {
            aiManager.config.primaryProvider = savedProvider
        }
    }

    private fun saveUrlFieldSilently() {
        val typedUrl = binding.etProviderBaseUrl.text?.toString()?.trim().orEmpty()
        if (typedUrl.isNotBlank()) {
            aiManager.config.setBaseUrl(inspectedProvider, typedUrl)
        }
    }

    private fun selectProviderChip(provider: MotionAiProvider) {
        val chipId = when (provider) {
            MotionAiProvider.APIQIK -> binding.chipProvApiqik.id
            MotionAiProvider.TOKENHARBOR -> binding.chipProvTokenHarbor.id
            MotionAiProvider.OPENROUTER -> binding.chipProvOpenRouter.id
            MotionAiProvider.GEMINI -> binding.chipProvGemini.id
            MotionAiProvider.GROQ -> binding.chipProvGroq.id
        }
        binding.chipGroupAiProvider.check(chipId)
    }

    private fun bindProviderUi() {
        val primary = aiManager.config.primaryProvider
        val isPrimary = inspectedProvider == primary

        binding.tvPrimaryOperatorSummary.text = "PRIMARY: ${primary.shortLabel}"
        binding.tvProviderCardTitle.text = "${inspectedProvider.displayName} Settings"

        binding.tvOperatorRoleNote.text = if (isPrimary) {
            "Active Primary Operator • Fails over keys & models ONLY inside ${inspectedProvider.shortLabel}"
        } else {
            "Viewing ${inspectedProvider.shortLabel} (Primary is still ${primary.shortLabel})"
        }
        binding.btnSetPrimaryOperator.text = if (isPrimary) "✓ ACTIVE PRIMARY" else "Set as Primary"
        binding.btnSetPrimaryOperator.isEnabled = !isPrimary

        binding.etProviderBaseUrl.setText(aiManager.config.getBaseUrl(inspectedProvider))
        binding.etProviderBaseUrl.hint = inspectedProvider.defaultBaseUrl
        binding.tilOrApiKey.hint = inspectedProvider.keyHint
        binding.tvOrConnectionStatus.text = aiManager.config.getLastStatus(inspectedProvider)

        suppressAutoSelectToggle = true
        binding.swOrAutoSelect.isChecked = aiManager.config.isAutoSelectModel(inspectedProvider)
        suppressAutoSelectToggle = false

        refreshProviderChipLabels()
        refreshKeyBadge()
        renderKeyPool()
        refreshUsageTelemetry()
        refreshModelsUi()
    }

    private fun refreshProviderChipLabels() {
        fun chipText(p: MotionAiProvider): String {
            val count = aiManager.config.getKeys(p).size
            val star = if (aiManager.config.primaryProvider == p) "★ " else ""
            return if (count > 0) "$star${p.shortLabel} ($count)" else "$star${p.shortLabel}"
        }
        binding.chipProvApiqik.text = chipText(MotionAiProvider.APIQIK)
        binding.chipProvTokenHarbor.text = chipText(MotionAiProvider.TOKENHARBOR)
        binding.chipProvOpenRouter.text = chipText(MotionAiProvider.OPENROUTER)
        binding.chipProvGemini.text = chipText(MotionAiProvider.GEMINI)
        binding.chipProvGroq.text = chipText(MotionAiProvider.GROQ)
    }

    fun refreshKeyBadge() {
        val keys = aiManager.config.getKeys(inspectedProvider)
        val healthyCount = keys.count { it.isAvailableNow() }
        binding.tvOrKeyStatusBadge.text = if (keys.isNotEmpty()) {
            "$healthyCount/${keys.size} Ready • ${aiManager.config.getMaskedApiKey(inspectedProvider)}"
        } else {
            "${inspectedProvider.shortLabel} Key Needed"
        }
    }

    private fun renderKeyPool() {
        val pool = aiManager.config.getKeys(inspectedProvider)
        binding.tvProviderKeyPoolCount.text =
            "Saved ${inspectedProvider.shortLabel} Keys (${pool.size}) — Rotates within ${inspectedProvider.shortLabel} on quota/limit errors"

        val container = binding.layoutProviderKeyPool
        container.removeAllViews()

        if (pool.isEmpty()) {
            val emptyTv = TextView(context).apply {
                text = "No keys added yet for ${inspectedProvider.shortLabel}. Add 1 or more keys above."
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(dp(4), dp(4), dp(4), dp(6))
            }
            container.addView(emptyTv)
            return
        }

        val now = System.currentTimeMillis()
        for (entry in pool) {
            container.addView(buildKeyPoolRow(entry, now))
        }
    }

    private fun buildKeyPoolRow(entry: ProviderApiKeyEntry, nowMs: Long): View {
        val provider = inspectedProvider
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(if (entry.isActive) Color.parseColor("#1822C55E") else Color.parseColor("#12FFFFFF"))
                setStroke(
                    dp(1),
                    if (entry.isActive) Color.parseColor("#22C55E") else Color.parseColor("#3394A3B8")
                )
            }
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val tvLabel = TextView(context).apply {
            text = entry.label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val (statusText, statusColor) = when {
            entry.isActive && entry.isAvailableNow(nowMs) -> "ACTIVE" to Color.parseColor("#22C55E")
            entry.status == ProviderKeyStatus.INVALID -> "INVALID" to Color.parseColor("#EF4444")
            entry.status == ProviderKeyStatus.COOLDOWN && nowMs < entry.cooldownUntilMs -> {
                val leftSec = ((entry.cooldownUntilMs - nowMs) / 1000L).coerceAtLeast(1L)
                "COOLDOWN ${leftSec}s" to Color.parseColor("#F59E0B")
            }
            else -> "STANDBY" to Color.parseColor("#38BDF8")
        }

        val tvBadge = TextView(context).apply {
            text = statusText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(statusColor)
        }

        headerRow.addView(tvLabel)
        headerRow.addView(tvBadge)
        card.addView(headerRow)

        val tvMask = TextView(context).apply {
            text = buildString {
                append(entry.maskedKey())
                if (entry.lastError.isNotBlank()) append(" • ${entry.lastError}")
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, dp(3), 0, dp(6))
        }
        card.addView(tvMask)

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }

        if (!entry.isActive) {
            val btnUse = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Use"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                minimumHeight = dp(48)
                minHeight = dp(48)
                setOnClickListener {
                    aiManager.config.selectKey(provider, entry.id)
                    bindProviderUi()
                    onStatusUpdated()
                }
            }
            btnRow.addView(btnUse)
        }

        val btnTest = MaterialButton(context, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = "Test"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            minimumHeight = dp(48)
            minHeight = dp(48)
            setOnClickListener {
                binding.tvOrConnectionStatus.text = "Testing ${entry.label}..."
                scope.launch {
                    val res = aiManager.client.testConnection(entry.key, provider)
                    binding.tvOrConnectionStatus.text = "${entry.label}: ${res.message}"
                    if (res.success) {
                        aiManager.config.markKeyHealthy(provider, entry.id)
                    }
                    bindProviderUi()
                    onStatusUpdated()
                }
            }
        }
        btnRow.addView(btnTest)

        val btnRemove = MaterialButton(context, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = "Remove"
            setTextColor(Color.parseColor("#EF4444"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            minimumHeight = dp(48)
            minHeight = dp(48)
            setOnClickListener {
                aiManager.config.removeKey(provider, entry.id)
                bindProviderUi()
                onStatusUpdated()
            }
        }
        btnRow.addView(btnRemove)
        card.addView(btnRow)

        return card
    }

    fun refreshUsageTelemetry() {
        val stats = aiManager.config.getUsageStats()
        val inspectedModel = aiManager.config.getSelectedModelId(inspectedProvider)
        val autoMode = aiManager.config.isAutoSelectModel(inspectedProvider)
        val primary = aiManager.config.primaryProvider
        binding.tvOrUsageStats.text =
            "Primary: ${primary.shortLabel} (${aiManager.config.getSelectedModelId(primary)}) • Requests: ${stats.totalRequests} • Tokens: ${stats.totalPromptTokens + stats.totalCompletionTokens}\n" +
                "Viewing ${inspectedProvider.shortLabel} Model: $inspectedModel (${if (autoMode) "Auto-Select ON" else "Locked"})"
    }

    fun refreshModelsUi() {
        val filtered = aiManager.modelRepository.filterModels(currentQuery, currentFilterMode, inspectedProvider)
        val freeCount = filtered.count { it.isFree }
        val activeModelId = aiManager.config.getSelectedModelId(inspectedProvider)
        modelAdapter.submitList(filtered, activeModelId)
        val freeText = if (freeCount > 0) " ($freeCount free)" else ""
        binding.tvOrModelsCount.text = "${filtered.size} ${inspectedProvider.shortLabel} models shown$freeText"
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    private class OpenRouterModelAdapter(
        private val onSelect: (OpenRouterModelInfo) -> Unit
    ) : RecyclerView.Adapter<OpenRouterModelAdapter.Holder>() {

        private var items = listOf<OpenRouterModelInfo>()
        private var activeId: String = ""

        fun submitList(list: List<OpenRouterModelInfo>, selectedId: String) {
            items = list.toList()
            activeId = selectedId
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val binding = ItemOpenrouterModelBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(binding)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])

        override fun getItemCount(): Int = items.size

        inner class Holder(private val b: ItemOpenrouterModelBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(model: OpenRouterModelInfo) {
                b.tvOrModelName.text = model.name
                b.tvOrModelId.text = "${model.id} • ${(model.contextLength / 1000).coerceAtLeast(1)}K ctx"
                b.tvOrModelPriceBadge.text = when {
                    model.isFree -> "FREE"
                    !model.pricingKnown -> model.provider.uppercase()
                    else -> "$${"%.2f".format(model.promptPricePerMillionUsd)}/M"
                }
                b.tvOrModelCaps.text = buildString {
                    if (model.supportsJsonOutput) append("JSON ")
                    if (model.supportsVision) append("• Vision ")
                    if (model.supportsToolCalling) append("• Tools")
                }.trim().ifBlank { "Text" }

                val isSelected = model.id == activeId
                b.tvOrSelectedBadge.visibility = if (isSelected) View.VISIBLE else View.GONE
                b.root.setOnClickListener { onSelect(model) }
            }
        }
    }
}
