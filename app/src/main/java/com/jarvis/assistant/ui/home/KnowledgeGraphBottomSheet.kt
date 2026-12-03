package com.jarvis.assistant.ui.home

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.jarvis.assistant.R
import com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager
import com.jarvis.assistant.automation.knowledge.KnowledgeSourceNode
import com.jarvis.assistant.automation.knowledge.SourceStatus
import com.jarvis.assistant.ui.memory.MemoryActivity
import java.util.Locale

/**
 * Interactive BottomSheet inspector displaying live active sources, indexed memories,
 * connected tools, and AI state driving the Living Orb Knowledge Graph.
 */
object KnowledgeGraphBottomSheet {

    fun show(context: Context) {
        val snapshot = KnowledgeGraphManager.snapshot.value
        val allSources = KnowledgeGraphManager.getAllSources()

        val textPrimary = resolveThemeColor(context, R.attr.themeTextPrimary, Color.WHITE)
        val textSecondary = resolveThemeColor(context, R.attr.themeTextSecondary, Color.LTGRAY)
        val textMuted = resolveThemeColor(context, R.attr.themeTextMuted, Color.GRAY)
        val accent = resolveThemeColor(context, R.attr.themeAccent, Color.parseColor("#2F6BFF"))
        val cardBorder = resolveThemeColor(context, R.attr.themeCardBorder, Color.parseColor("#33FFFFFF"))
        val surface = resolveThemeColor(context, R.attr.themeBg, Color.parseColor("#0F172A"))

        val dialog = BottomSheetDialog(context)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 20), dp(context, 18), dp(context, 20), dp(context, 20))
            background = GradientDrawable().apply {
                setColor(surface)
                val r = dp(context, 24).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setStroke(dp(context, 1), cardBorder)
            }
        }

        // Header Row
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(context).apply {
            text = context.getString(R.string.knowledge_graph_title)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
        })
        titleCol.addView(TextView(context).apply {
            text = "${snapshot.activeSources.size} active on orb • ${snapshot.totalLayerCount} connected layers • ${snapshot.orbState.displayLabel}"
            textSize = 12f
            setTextColor(textSecondary)
            setPadding(0, dp(context, 2), 0, 0)
        })
        headerRow.addView(titleCol)

        headerRow.addView(ImageButton(context).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(textMuted)
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = context.getString(R.string.close_knowledge_inspector)
            layoutParams = LinearLayout.LayoutParams(dp(context, 48), dp(context, 48))
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(headerRow)

        if (snapshot.activeQuery.isNotBlank()) {
            root.addView(TextView(context).apply {
                text = "Active focus: \"${snapshot.activeQuery}\""
                textSize = 12f
                setTextColor(accent)
                setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8))
                background = GradientDrawable().apply {
                    setColor(Color.argb(24, Color.red(accent), Color.green(accent), Color.blue(accent)))
                    cornerRadius = dp(context, 12).toFloat()
                    setStroke(dp(context, 1), Color.argb(72, Color.red(accent), Color.green(accent), Color.blue(accent)))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(context, 10) }
            })
        }

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(context, 340)
            ).apply { topMargin = dp(context, 14) }
        }
        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listContainer)

        val activeNodes = allSources.filter {
            it.status == SourceStatus.FETCHING ||
                it.status == SourceStatus.ACTIVE ||
                it.status == SourceStatus.ERROR ||
                it.status == SourceStatus.DONE
        }
        val indexedNodes = allSources.filter { it.status == SourceStatus.INDEXED }

        if (activeNodes.isNotEmpty()) {
            listContainer.addView(sectionLabel(context, "ACTIVE & RECENT SOURCES", textMuted))
            activeNodes.forEach { node ->
                listContainer.addView(buildNodeCard(context, node, textPrimary, textSecondary, accent, cardBorder))
            }
        }

        if (indexedNodes.isNotEmpty()) {
            listContainer.addView(sectionLabel(context, "INDEXED CONTEXT LAYERS", textMuted))
            indexedNodes.forEach { node ->
                listContainer.addView(buildNodeCard(context, node, textPrimary, textSecondary, accent, cardBorder))
            }
        }

        if (allSources.isEmpty()) {
            listContainer.addView(TextView(context).apply {
                text = "No saved memories or active tools indexed yet. Talk to JARVIS or add entries in Memory Core to populate your Knowledge Graph."
                textSize = 13f
                setTextColor(textMuted)
                setPadding(dp(context, 8), dp(context, 24), dp(context, 8), dp(context, 24))
            })
        }

        root.addView(scroll)

        // Footer button to open Memory Core
        root.addView(Button(context).apply {
            text = context.getString(R.string.open_memory_core)
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(accent)
                cornerRadius = dp(context, 14).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(context, 48)
            ).apply { topMargin = dp(context, 14) }
            setOnClickListener {
                dialog.dismiss()
                context.startActivity(Intent(context, MemoryActivity::class.java))
            }
        })

        dialog.setContentView(root)
        dialog.show()
    }

    private fun sectionLabel(context: Context, title: String, color: Int): TextView {
        return TextView(context).apply {
            text = title
            textSize = 10.5f
            letterSpacing = 0.08f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(color)
            setPadding(0, dp(context, 6), 0, dp(context, 6))
        }
    }

    private fun buildNodeCard(
        context: Context,
        node: KnowledgeSourceNode,
        textPrimary: Int,
        textSecondary: Int,
        accent: Int,
        cardBorder: Int
    ): View {
        val statusColor = when (node.status) {
            SourceStatus.FETCHING -> Color.parseColor("#F59E0B")
            SourceStatus.ACTIVE -> accent
            SourceStatus.DONE -> Color.parseColor("#10B981")
            SourceStatus.ERROR -> Color.parseColor("#EF4444")
            SourceStatus.INDEXED -> Color.parseColor("#64748B")
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
            background = GradientDrawable().apply {
                setColor(Color.argb(26, Color.red(accent), Color.green(accent), Color.blue(accent)))
                cornerRadius = dp(context, 14).toFloat()
                setStroke(dp(context, 1), cardBorder)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(context, 8) }
        }

        val dot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(statusColor)
            }
            layoutParams = LinearLayout.LayoutParams(dp(context, 9), dp(context, 9)).apply {
                marginEnd = dp(context, 10)
            }
        }
        card.addView(dot)

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(context).apply {
            text = node.type.badgeTag
            textSize = 9.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(accent)
            setPadding(dp(context, 5), dp(context, 2), dp(context, 5), dp(context, 2))
            background = GradientDrawable().apply {
                setColor(Color.argb(36, Color.red(accent), Color.green(accent), Color.blue(accent)))
                cornerRadius = dp(context, 6).toFloat()
            }
        })
        titleRow.addView(TextView(context).apply {
            text = node.title
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
            setPadding(dp(context, 7), 0, 0, 0)
            maxLines = 1
        })
        textCol.addView(titleRow)

        val subtitle = node.subtitle.ifBlank { node.detail.ifBlank { node.type.displayName } }
        textCol.addView(TextView(context).apply {
            text = subtitle
            textSize = 11.5f
            setTextColor(textSecondary)
            maxLines = 2
            setPadding(0, dp(context, 2), 0, 0)
        })
        card.addView(textCol)

        val pct = kotlin.math.round(node.relevanceScore * 100f).toInt().coerceIn(0, 100)
        val statusLabel = node.status.wireKey.uppercase(Locale.ROOT)
        card.addView(TextView(context).apply {
            text = "$statusLabel\n$pct%"
            textSize = 10f
            gravity = Gravity.END
            setTextColor(statusColor)
            setPadding(dp(context, 8), 0, 0, 0)
        })

        return card
    }

    private fun resolveThemeColor(context: Context, attrId: Int, fallback: Int): Int {
        val tv = TypedValue()
        return if (context.theme.resolveAttribute(attrId, tv, true) && tv.data != 0) tv.data else fallback
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
