package com.jarvis.assistant.ui.orb

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.view.setPadding
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jarvis.assistant.R
import com.jarvis.assistant.orb.LivingOrbCoordinator
import com.jarvis.assistant.orb.LivingOrbRenderState
import com.jarvis.assistant.orb.OrbCombinationPreset
import com.jarvis.assistant.orb.OrbCustomization
import com.jarvis.assistant.orb.OrbFilterTab
import com.jarvis.assistant.orb.OrbPreset
import com.jarvis.assistant.orb.OrbRegistry
import java.util.Locale

/**
 * Dynamic Orb Library Sidebar bottom sheet.
 * Provides live search, 11 filter tabs, 8 curated Multi-Orb Combinations,
 * live Home WebView preview, Set Main, Pin/Remove/Reorder Satellites, Favorites,
 * per-orb customization (speed, density, glow, colors), and quick access to Engine Settings.
 */
class OrbSidebarBottomSheet(
    private val context: Context,
    private val onPreviewPreset: (OrbPreset, OrbCustomization) -> Unit,
    private val onPreviewCleared: () -> Unit
) {

    private var activeTab: OrbFilterTab = OrbFilterTab.ALL
    private var searchQuery: String = ""
    private var dialog: BottomSheetDialog? = null

    fun show() {
        val controller = LivingOrbCoordinator.controller
        val bsDialog = BottomSheetDialog(context)
        dialog = bsDialog

        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val bgColor = resolveThemeColor(context, R.attr.themeBg, Color.parseColor("#0B1120"))
        val cardBg = resolveThemeColor(context, R.attr.themeCardBg, Color.parseColor("#111A2E"))
        val borderColor = resolveThemeColor(context, R.attr.themeCardBorder, Color.parseColor("#1E293B"))
        val textPrimary = resolveThemeColor(context, R.attr.themeTextPrimary, Color.WHITE)
        val textMuted = resolveThemeColor(context, R.attr.themeTextMuted, Color.parseColor("#94A3B8"))
        val accentColor = resolveThemeColor(context, R.attr.themeAccent, Color.parseColor("#38BDF8"))
        val inputBg = resolveThemeColor(context, R.attr.themeInputBg, Color.parseColor("#162238"))

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(18))
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadii = floatArrayOf(
                    dp(24).toFloat(), dp(24).toFloat(),
                    dp(24).toFloat(), dp(24).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
        }

        // Drag handle
        root.addView(View(context).apply {
            background = GradientDrawable().apply {
                setColor(borderColor)
                cornerRadius = dp(3).toFloat()
            }
        }, LinearLayout.LayoutParams(dp(40), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(10)
        })

        // Top Bar
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val tvTitle = TextView(context).apply {
            text = "Living Orb Library (27 Orbs)"
            textSize = 18.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
        }
        val tvActiveSummary = TextView(context).apply {
            textSize = 12f
            setTextColor(accentColor)
        }
        titleCol.addView(tvTitle)
        titleCol.addView(tvActiveSummary)
        topBar.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val btnSettings = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Engine"
            textSize = 12f
            minHeight = dp(48)
            contentDescription = "Open Living Orb engine settings"
            setTextColor(accentColor)
            strokeColor = ColorStateList.valueOf(borderColor)
            setOnClickListener {
                OrbSettingsBottomSheet.show(context)
            }
        }
        topBar.addView(btnSettings)
        root.addView(topBar)

        // Active Satellites Reorder Strip
        val satelliteStripContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(6))
        }
        root.addView(satelliteStripContainer)

        // Search input
        val etSearch = EditText(context).apply {
            hint = "Search 27 orbs, roles, neural, audio, galaxy..."
            textSize = 13.5f
            setTextColor(textPrimary)
            setHintTextColor(textMuted)
            minimumHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            isSingleLine = true
            contentDescription = "Search Living Orb presets"
            background = GradientDrawable().apply {
                setColor(inputBg)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), borderColor)
            }
        }
        root.addView(etSearch, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
            bottomMargin = dp(8)
        })

        // Horizontal Filter Tabs (11 tabs)
        val tabScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        val tabRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        tabScroll.addView(tabRow)
        root.addView(tabScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        // RecyclerView for Filtered Orbs & Preset Combinations
        val recyclerView = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            clipToPadding = false
        }
        val maxListHeight = (context.resources.displayMetrics.heightPixels * 0.56f).toInt().coerceAtLeast(dp(320))
        root.addView(recyclerView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxListHeight))

        lateinit var refreshAll: () -> Unit

        val listItems = mutableListOf<SidebarRow>()
        val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemViewType(position: Int): Int = when (listItems[position]) {
                is SidebarRow.SectionHeader -> 0
                is SidebarRow.CombinationCard -> 1
                is SidebarRow.OrbCard -> 2
            }

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val container = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                return object : RecyclerView.ViewHolder(container) {}
            }

            override fun getItemCount(): Int = listItems.size

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val box = holder.itemView as LinearLayout
                box.removeAllViews()
                when (val item = listItems[position]) {
                    is SidebarRow.SectionHeader -> {
                        box.addView(TextView(context).apply {
                            text = item.title
                            textSize = 13f
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(accentColor)
                            setPadding(dp(4), dp(8), dp(4), dp(6))
                        })
                    }
                    is SidebarRow.CombinationCard -> {
                        box.addView(
                            buildCombinationCard(
                                combo = item.combo,
                                isSelected = item.isSelected,
                                cardBg = cardBg,
                                borderColor = borderColor,
                                textPrimary = textPrimary,
                                textMuted = textMuted,
                                accentColor = accentColor,
                                dp = ::dp,
                                onApply = {
                                    controller.applyCombinationPreset(item.combo.id)
                                    onPreviewCleared()
                                    refreshAll()
                                }
                            )
                        )
                    }
                    is SidebarRow.OrbCard -> {
                        box.addView(
                            buildOrbPresetCard(
                                preset = item.preset,
                                state = item.state,
                                cardBg = cardBg,
                                borderColor = borderColor,
                                textPrimary = textPrimary,
                                textMuted = textMuted,
                                accentColor = accentColor,
                                dp = ::dp,
                                onPreview = {
                                    val custom = item.state.orbCustomizations[item.preset.id] ?: OrbCustomization()
                                    onPreviewPreset(item.preset, custom)
                                },
                                onSetMain = {
                                    controller.setMainOrb(item.preset.id)
                                    onPreviewCleared()
                                    refreshAll()
                                },
                                onToggleSatellite = { isPinned ->
                                    if (isPinned) controller.removeSatellite(item.preset.id)
                                    else controller.addSatellite(item.preset.id)
                                    refreshAll()
                                },
                                onToggleFavorite = {
                                    controller.toggleFavorite(item.preset.id)
                                    refreshAll()
                                },
                                onCustomize = {
                                    showCustomizationDialog(item.preset, item.state.orbCustomizations[item.preset.id] ?: OrbCustomization()) {
                                        refreshAll()
                                    }
                                }
                            )
                        )
                    }
                }
            }
        }
        recyclerView.adapter = adapter

        fun rebuildTabs() {
            tabRow.removeAllViews()
            OrbFilterTab.values().forEach { tab ->
                val selected = tab == activeTab
                val chip = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = tab.displayName
                    textSize = 11.5f
                    minHeight = dp(48)
                    insetTop = dp(2)
                    insetBottom = dp(2)
                    setPadding(dp(12), 0, dp(12), 0)
                    contentDescription = "Filter orbs by ${tab.displayName}"
                    if (selected) {
                        backgroundTintList = ColorStateList.valueOf(accentColor)
                        setTextColor(Color.WHITE)
                        strokeColor = ColorStateList.valueOf(accentColor)
                    } else {
                        backgroundTintList = ColorStateList.valueOf(cardBg)
                        setTextColor(textPrimary)
                        strokeColor = ColorStateList.valueOf(borderColor)
                    }
                    setOnClickListener {
                        activeTab = tab
                        refreshAll()
                    }
                }
                tabRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                    marginEnd = dp(6)
                })
            }
        }

        fun rebuildSatelliteStrip(state: LivingOrbRenderState) {
            satelliteStripContainer.removeAllViews()
            val pinnedIds = state.visibleSatellites.filter { it.isUserPinned }.map { it.presetId }
            val activeList = state.visibleSatellites
            if (activeList.isEmpty()) {
                satelliteStripContainer.addView(TextView(context).apply {
                    text = "Satellites: Auto (${if (state.settings.autoOrchestrateSatellites) "Contextual" else "None"})"
                    textSize = 11.5f
                    setTextColor(textMuted)
                })
                return
            }
            satelliteStripContainer.addView(TextView(context).apply {
                text = "Active Satellites (${activeList.size}/${state.settings.maxVisibleSatellites})" +
                    if (state.hiddenSatelliteOverflowCount > 0) " • +${state.hiddenSatelliteOverflowCount} queued" else ""
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(textPrimary)
                setPadding(0, 0, 0, dp(4))
            })

            val stripScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
            val stripRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            activeList.forEach { sat ->
                val satPreset = OrbRegistry.getById(sat.presetId)
                val satColor = parseHexSafe(satPreset.visualSpec.primaryHex, accentColor)
                val pill = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(4), dp(8), dp(4))
                    minimumHeight = dp(48)
                    background = GradientDrawable().apply {
                        setColor(cardBg)
                        cornerRadius = dp(14).toFloat()
                        setStroke(dp(1), satColor)
                    }
                }
                pill.addView(View(context).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(satColor)
                    }
                }, LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(6) })

                pill.addView(TextView(context).apply {
                    text = satPreset.name + if (sat.isUserPinned) "" else " (Auto)"
                    textSize = 11.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(textPrimary)
                    setPadding(0, 0, dp(6), 0)
                })

                if (sat.isUserPinned) {
                    val idx = pinnedIds.indexOf(sat.presetId)
                    if (pinnedIds.size > 1 && idx > 0) {
                        pill.addView(TextView(context).apply {
                            text = "◀"
                            textSize = 13f
                            setTextColor(accentColor)
                            setPadding(dp(8), dp(10), dp(8), dp(10))
                            contentDescription = "Move ${satPreset.name} satellite earlier"
                            setOnClickListener {
                                val reordered = pinnedIds.toMutableList()
                                val tmp = reordered[idx - 1]
                                reordered[idx - 1] = reordered[idx]
                                reordered[idx] = tmp
                                controller.reorderSatellites(reordered)
                                refreshAll()
                            }
                        })
                    }
                    pill.addView(TextView(context).apply {
                        text = "✕"
                        textSize = 13f
                        setTextColor(Color.parseColor("#EF4444"))
                        setPadding(dp(8), dp(10), dp(6), dp(10))
                        contentDescription = "Remove ${satPreset.name} satellite"
                        setOnClickListener {
                            controller.removeSatellite(sat.presetId)
                            refreshAll()
                        }
                    })
                }
                stripRow.addView(pill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                    marginEnd = dp(8)
                })
            }
            stripScroll.addView(stripRow)
            satelliteStripContainer.addView(stripScroll)
        }

        refreshAll = {
            val state = controller.stateFlow.value
            tvActiveSummary.text = "Main: ${state.mainOrb.code} ${state.mainOrb.name}"
            rebuildTabs()
            rebuildSatelliteStrip(state)

            listItems.clear()
            if (activeTab == OrbFilterTab.CUSTOM_PRESETS) {
                listItems.add(SidebarRow.SectionHeader("CURATED MULTI-ORB COMBINATIONS (8 PRESETS)"))
                OrbRegistry.combinations.filter { combo ->
                    searchQuery.isBlank() ||
                        combo.name.lowercase().contains(searchQuery.lowercase()) ||
                        combo.description.lowercase().contains(searchQuery.lowercase())
                }.forEach { combo ->
                    listItems.add(SidebarRow.CombinationCard(combo, state.selectedCombinationId == combo.id))
                }
            } else {
                if (activeTab == OrbFilterTab.ALL && searchQuery.isBlank()) {
                    listItems.add(SidebarRow.SectionHeader("QUICK MULTI-ORB COMBINATIONS"))
                    OrbRegistry.combinations.take(3).forEach { combo ->
                        listItems.add(SidebarRow.CombinationCard(combo, state.selectedCombinationId == combo.id))
                    }
                    listItems.add(SidebarRow.SectionHeader("ALL 27 ORB PRESETS"))
                }
                val filtered = OrbRegistry.filterPresets(activeTab, searchQuery, state.favoriteOrbIds)
                if (filtered.isEmpty()) {
                    listItems.add(SidebarRow.SectionHeader("No orbs matched '$searchQuery'"))
                } else {
                    filtered.forEach { preset ->
                        listItems.add(SidebarRow.OrbCard(preset, state))
                    }
                }
            }
            adapter.notifyDataSetChanged()
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString().orEmpty()
                refreshAll()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        refreshAll()
        bsDialog.setOnDismissListener {
            onPreviewCleared()
        }
        bsDialog.setContentView(root)
        bsDialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        bsDialog.behavior.skipCollapsed = true
        bsDialog.show()
    }

    private fun buildCombinationCard(
        combo: OrbCombinationPreset,
        isSelected: Boolean,
        cardBg: Int,
        borderColor: Int,
        textPrimary: Int,
        textMuted: Int,
        accentColor: Int,
        dp: (Int) -> Int,
        onApply: () -> Unit
    ): View {
        val mainPreset = OrbRegistry.getById(combo.mainOrbId)
        val mainColor = parseHexSafe(mainPreset.visualSpec.primaryHex, accentColor)
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14))
            background = GradientDrawable().apply {
                setColor(cardBg)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(if (isSelected) 2 else 1), if (isSelected) accentColor else borderColor)
            }
        }
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(createOrbSwatchView(mainPreset, OrbCustomization(), dp(36)))
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        col.addView(TextView(context).apply {
            text = combo.name
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
        })
        col.addView(TextView(context).apply {
            text = "${combo.categoryBadge} • Main: ${mainPreset.name} + ${combo.satelliteOrbIds.size} satellites"
            textSize = 11.5f
            setTextColor(mainColor)
        })
        topRow.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        topRow.addView(MaterialButton(context).apply {
            text = if (isSelected) "Active" else "Apply"
            textSize = 11.5f
            minHeight = dp(48)
            contentDescription = "Apply ${combo.name} combination preset"
            backgroundTintList = ColorStateList.valueOf(if (isSelected) Color.parseColor("#10B981") else accentColor)
            setTextColor(Color.WHITE)
            setOnClickListener { onApply() }
        })
        card.addView(topRow)

        card.addView(TextView(context).apply {
            text = combo.description
            textSize = 12f
            setTextColor(textMuted)
            setPadding(0, dp(8), 0, 0)
        })

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
        }
    }

    private fun buildOrbPresetCard(
        preset: OrbPreset,
        state: LivingOrbRenderState,
        cardBg: Int,
        borderColor: Int,
        textPrimary: Int,
        textMuted: Int,
        accentColor: Int,
        dp: (Int) -> Int,
        onPreview: () -> Unit,
        onSetMain: () -> Unit,
        onToggleSatellite: (isPinned: Boolean) -> Unit,
        onToggleFavorite: () -> Unit,
        onCustomize: () -> Unit
    ): View {
        val isMain = state.mainOrb.id == preset.id
        val isPinnedSat = state.visibleSatellites.any { it.presetId == preset.id && it.isUserPinned }
        val isAutoSat = !isPinnedSat && state.visibleSatellites.any { it.presetId == preset.id }
        val isFav = preset.id in state.favoriteOrbIds
        val custom = state.orbCustomizations[preset.id] ?: OrbCustomization()
        val orbColor = parseHexSafe(custom.customPrimaryHex.ifBlank { preset.visualSpec.primaryHex }, accentColor)

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14))
            background = GradientDrawable().apply {
                setColor(cardBg)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(if (isMain || isPinnedSat) 2 else 1), when {
                    isMain -> orbColor
                    isPinnedSat -> Color.parseColor("#10B981")
                    else -> borderColor
                })
            }
        }

        // Top info row
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(createOrbSwatchView(preset, custom, dp(42)))

        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        titleCol.addView(TextView(context).apply {
            text = "${preset.code} · ${preset.name}"
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
        })
        titleCol.addView(TextView(context).apply {
            text = "${preset.category.displayName} • ${preset.role.label}"
            textSize = 11.5f
            setTextColor(orbColor)
        })
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // Status pill
        val statusLabel = when {
            isMain -> "MAIN"
            isPinnedSat -> "SAT"
            isAutoSat -> "AUTO"
            else -> "READY"
        }
        val statusBgColor = when {
            isMain -> orbColor
            isPinnedSat -> Color.parseColor("#10B981")
            isAutoSat -> Color.parseColor("#F59E0B")
            else -> textMuted
        }
        header.addView(TextView(context).apply {
            text = statusLabel
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(statusBgColor)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.argb(30, Color.red(statusBgColor), Color.green(statusBgColor), Color.blue(statusBgColor)))
                cornerRadius = dp(8).toFloat()
            }
        })

        // Favorite Star button (min 48dp touch target)
        header.addView(TextView(context).apply {
            text = if (isFav) "★" else "☆"
            textSize = 20f
            gravity = Gravity.CENTER
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setTextColor(if (isFav) Color.parseColor("#FACC15") else textMuted)
            contentDescription = if (isFav) "Remove ${preset.name} from favorites" else "Add ${preset.name} to favorites"
            setOnClickListener { onToggleFavorite() }
        })
        card.addView(header)

        // Description + Usage
        card.addView(TextView(context).apply {
            text = preset.shortDescription
            textSize = 12.5f
            setTextColor(textPrimary)
            setPadding(0, dp(8), 0, 0)
        })
        card.addView(TextView(context).apply {
            text = "Best for: ${preset.recommendedUsage}"
            textSize = 11.5f
            setTextColor(textMuted)
            setPadding(0, dp(3), 0, dp(8))
        })

        // Action row (Preview, Set Main, + Satellite, Customize)
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        actions.addView(MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Preview"
            textSize = 11f
            minHeight = dp(48)
            insetTop = 0
            insetBottom = 0
            setPadding(dp(6), 0, dp(6), 0)
            setTextColor(textPrimary)
            strokeColor = ColorStateList.valueOf(borderColor)
            contentDescription = "Preview ${preset.name} on home orb"
            setOnClickListener { onPreview() }
        }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) })

        actions.addView(MaterialButton(context).apply {
            text = if (isMain) "Main ✓" else "Set Main"
            textSize = 11f
            minHeight = dp(48)
            insetTop = 0
            insetBottom = 0
            isEnabled = !isMain
            setPadding(dp(6), 0, dp(6), 0)
            backgroundTintList = ColorStateList.valueOf(if (isMain) borderColor else accentColor)
            setTextColor(Color.WHITE)
            contentDescription = "Set ${preset.name} as Main Orb"
            setOnClickListener { onSetMain() }
        }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) })

        actions.addView(MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = if (isPinnedSat) "− Sat" else "+ Sat"
            textSize = 11f
            minHeight = dp(48)
            insetTop = 0
            insetBottom = 0
            isEnabled = !isMain
            setPadding(dp(6), 0, dp(6), 0)
            setTextColor(if (isPinnedSat) Color.parseColor("#EF4444") else Color.parseColor("#10B981"))
            strokeColor = ColorStateList.valueOf(borderColor)
            contentDescription = if (isPinnedSat) "Remove ${preset.name} satellite" else "Add ${preset.name} as satellite orb"
            setOnClickListener { onToggleSatellite(isPinnedSat) }
        }, LinearLayout.LayoutParams(0, dp(48), 0.9f).apply { marginEnd = dp(4) })

        actions.addView(MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Tune"
            textSize = 11f
            minHeight = dp(48)
            insetTop = 0
            insetBottom = 0
            setPadding(dp(6), 0, dp(6), 0)
            setTextColor(accentColor)
            strokeColor = ColorStateList.valueOf(borderColor)
            contentDescription = "Customize ${preset.name} colors and physics"
            setOnClickListener { onCustomize() }
        }, LinearLayout.LayoutParams(0, dp(48), 0.85f))

        card.addView(actions)

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
        }
    }

    private fun createOrbSwatchView(preset: OrbPreset, custom: OrbCustomization, sizePx: Int): View {
        val primary = parseHexSafe(custom.customPrimaryHex.ifBlank { preset.visualSpec.primaryHex }, Color.parseColor("#38BDF8"))
        val accent = parseHexSafe(custom.customAccentHex.ifBlank { preset.visualSpec.accentHex }, Color.WHITE)
        val deep = parseHexSafe(preset.visualSpec.deepHex, Color.parseColor("#0B1120"))
        return View(context).apply {
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(accent, primary, deep)
            ).apply {
                shape = GradientDrawable.OVAL
                setStroke((sizePx * 0.06f).toInt().coerceAtLeast(2), accent)
            }
        }
    }

    private fun showCustomizationDialog(
        preset: OrbPreset,
        initial: OrbCustomization,
        onSaved: () -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val controller = LivingOrbCoordinator.controller
        var working = initial

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }

        val textPrimary = resolveThemeColor(context, R.attr.themeTextPrimary, Color.WHITE)
        val accentColor = resolveThemeColor(context, R.attr.themeAccent, Color.parseColor("#38BDF8"))

        fun addRangeSlider(label: String, startVal: Float, min: Float, max: Float, onVal: (Float) -> Unit) {
            val tv = TextView(context).apply {
                text = "$label: ${String.format(Locale.US, "%.2fx", startVal)}"
                textSize = 13f
                setTextColor(textPrimary)
            }
            container.addView(tv)
            val steps = 100
            val seek = SeekBar(context).apply {
                this.max = steps
                this.progress = (((startVal - min) / (max - min)) * steps).toInt().coerceIn(0, steps)
                minimumHeight = dp(48)
                progressTintList = ColorStateList.valueOf(accentColor)
                thumbTintList = ColorStateList.valueOf(accentColor)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        val v = min + (progress.toFloat() / steps) * (max - min)
                        tv.text = "$label: ${String.format(Locale.US, "%.2fx", v)}"
                        if (fromUser) onVal(v)
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                    override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
                })
            }
            container.addView(seek)
        }

        addRangeSlider("Motion Speed", working.speedMultiplier, 0.3f, 2.5f) {
            working = working.copy(speedMultiplier = it)
            onPreviewPreset(preset, working)
        }
        addRangeSlider("Particle Density", working.particleDensity, 0.3f, 1.5f) {
            working = working.copy(particleDensity = it)
            onPreviewPreset(preset, working)
        }
        addRangeSlider("Glow Intensity", working.glowIntensity, 0.25f, 2.0f) {
            working = working.copy(glowIntensity = it)
            onPreviewPreset(preset, working)
        }

        container.addView(TextView(context).apply {
            text = "Quick Color Palettes (Primary / Accent)"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
            setPadding(0, dp(10), 0, dp(6))
        })

        val palettes = listOf(
            "Default" to ("" to ""),
            "Azure" to ("#2F6BFF" to "#38BDF8"),
            "Emerald" to ("#10B981" to "#5EEAD4"),
            "Solar Gold" to ("#F59E0B" to "#FDE047"),
            "Cyber Magenta" to ("#EC4899" to "#FDE047"),
            "Crimson" to ("#EF4444" to "#FB7185"),
            "Violet" to ("#8B5CF6" to "#22D3EE")
        )
        val paletteRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val paletteScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        palettes.forEach { (label, pair) ->
            paletteRow.addView(MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = label
                textSize = 11f
                minHeight = dp(48)
                setOnClickListener {
                    working = working.copy(customPrimaryHex = pair.first, customAccentHex = pair.second)
                    onPreviewPreset(preset, working)
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = dp(6) })
        }
        paletteScroll.addView(paletteRow)
        container.addView(paletteScroll)

        MaterialAlertDialogBuilder(context)
            .setTitle("Customize ${preset.name}")
            .setView(container)
            .setPositiveButton("Save Customization") { _, _ ->
                controller.updateOrbCustomization(preset.id, working)
                onSaved()
            }
            .setNeutralButton("Reset Preset") { _, _ ->
                controller.resetOrbCustomization(preset.id)
                onSaved()
            }
            .setNegativeButton("Cancel") { _, _ ->
                onPreviewCleared()
            }
            .show()
    }

    private fun parseHexSafe(hex: String, fallback: Int): Int = try {
        Color.parseColor(hex)
    } catch (_: Exception) {
        fallback
    }

    private fun resolveThemeColor(context: Context, attr: Int, fallback: Int): Int {
        val tv = TypedValue()
        return if (context.theme.resolveAttribute(attr, tv, true) && tv.data != 0) tv.data else fallback
    }

    private sealed class SidebarRow {
        data class SectionHeader(val title: String) : SidebarRow()
        data class CombinationCard(val combo: OrbCombinationPreset, val isSelected: Boolean) : SidebarRow()
        data class OrbCard(val preset: OrbPreset, val state: LivingOrbRenderState) : SidebarRow()
    }
}
