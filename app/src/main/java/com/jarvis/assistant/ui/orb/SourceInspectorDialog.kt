package com.jarvis.assistant.ui.orb

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.setPadding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.jarvis.assistant.R
import com.jarvis.assistant.orb.KnowledgeSourceNode
import com.jarvis.assistant.orb.LivingOrbCoordinator
import com.jarvis.assistant.orb.SourceStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Interactive Knowledge Source Inspector bottom sheet.
 * Displays real metadata and lifecycle status when a Knowledge Source Node,
 * curved Connection Line, or linked Satellite Orb is tapped.
 */
object SourceInspectorDialog {

    fun show(context: Context, initialSourceId: String? = null) {
        val controller = LivingOrbCoordinator.controller
        val snapshot = controller.stateFlow.value
        val activeSources = snapshot.activeSources

        val primarySource = initialSourceId?.let { id ->
            controller.getSourceById(id) ?: activeSources.firstOrNull { it.sourceId == id }
        } ?: activeSources.firstOrNull()

        val dialog = BottomSheetDialog(context)
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val bgColor = resolveThemeColor(context, R.attr.themeBg, Color.parseColor("#0B1120"))
        val cardBg = resolveThemeColor(context, R.attr.themeCardBg, Color.parseColor("#111A2E"))
        val borderColor = resolveThemeColor(context, R.attr.themeCardBorder, Color.parseColor("#1E293B"))
        val textPrimary = resolveThemeColor(context, R.attr.themeTextPrimary, Color.WHITE)
        val textMuted = resolveThemeColor(context, R.attr.themeTextMuted, Color.parseColor("#94A3B8"))
        val accentColor = resolveThemeColor(context, R.attr.themeAccent, Color.parseColor("#38BDF8"))

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(24))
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
            bottomMargin = dp(14)
        })

        // Header Row
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        titleColumn.addView(TextView(context).apply {
            text = "Knowledge Graph Inspector"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
        })
        titleColumn.addView(TextView(context).apply {
            text = "${activeSources.size} active node(s)" +
                if (snapshot.hiddenSourceOverflowCount > 0) " • +${snapshot.hiddenSourceOverflowCount} more" else ""
            textSize = 12f
            setTextColor(textMuted)
        })
        headerRow.addView(titleColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val clearBtn = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Prune Done"
            textSize = 12f
            minHeight = dp(48)
            contentDescription = "Remove completed knowledge graph sources"
            setTextColor(accentColor)
            strokeColor = ColorStateList.valueOf(borderColor)
            setOnClickListener {
                controller.pruneTransientSources()
                dialog.dismiss()
            }
        }
        headerRow.addView(clearBtn)
        root.addView(headerRow)

        val scroll = ScrollView(context).apply {
            isFillViewport = false
        }
        val contentCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(8))
        }
        scroll.addView(contentCol)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        fun addInfoCard(source: KnowledgeSourceNode, highlight: Boolean) {
            val connColor = parseHexSafe(source.connectionType.colorHex, accentColor)
            val statusColor = when (source.status) {
                SourceStatus.CONNECTED, SourceStatus.COMPLETED -> Color.parseColor("#10B981")
                SourceStatus.FAILED -> Color.parseColor("#EF4444")
                SourceStatus.RETRIEVING, SourceStatus.PROCESSING -> Color.parseColor("#F59E0B")
                else -> accentColor
            }
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14))
                background = GradientDrawable().apply {
                    setColor(cardBg)
                    cornerRadius = dp(16).toFloat()
                    setStroke(dp(if (highlight) 2 else 1), if (highlight) connColor else borderColor)
                }
            }

            // Title + Status pill
            val topRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(connColor)
                }
            }, LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(8) })

            topRow.addView(TextView(context).apply {
                text = source.name
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(textPrimary)
                maxLines = 2
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            topRow.addView(TextView(context).apply {
                text = source.status.displayName.uppercase(Locale.US)
                textSize = 10f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(statusColor)
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = GradientDrawable().apply {
                    setColor(Color.argb(32, Color.red(statusColor), Color.green(statusColor), Color.blue(statusColor)))
                    cornerRadius = dp(10).toFloat()
                }
            })
            card.addView(topRow)

            // Type & Connection Type
            card.addView(TextView(context).apply {
                text = "${source.type.displayName}  •  ${source.connectionType.label}"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(connColor)
                setPadding(0, dp(6), 0, 0)
            })

            if (source.connectionSummary.isNotBlank()) {
                card.addView(TextView(context).apply {
                    text = source.connectionSummary
                    textSize = 13f
                    setTextColor(textPrimary)
                    setPadding(0, dp(6), 0, 0)
                })
            }

            val metaParts = buildList {
                if (source.relatedTask.isNotBlank()) add("Task: ${source.relatedTask}")
                if (source.originMetadata.isNotBlank()) add("Origin: ${source.originMetadata}")
                add("Updated: ${formatTimestamp(source.updatedAtMs)}")
            }
            card.addView(TextView(context).apply {
                text = metaParts.joinToString("\n")
                textSize = 11.5f
                setTextColor(textMuted)
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(0, dp(8), 0, 0)
            })

            contentCol.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
        }

        if (primarySource == null && activeSources.isEmpty()) {
            contentCol.addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(20), dp(28), dp(20), dp(28))
                background = GradientDrawable().apply {
                    setColor(cardBg)
                    cornerRadius = dp(16).toFloat()
                    setStroke(dp(1), borderColor)
                }
                addView(TextView(context).apply {
                    text = "No Active Knowledge Sources Right Now"
                    textSize = 14.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(textPrimary)
                    gravity = Gravity.CENTER
                })
                addView(TextView(context).apply {
                    text = "Real sources appear automatically as you talk to JARVIS, recall memories, search the web, run automation tools, or generate studio assets."
                    textSize = 12.5f
                    setTextColor(textMuted)
                    gravity = Gravity.CENTER
                    setPadding(0, dp(8), 0, 0)
                })
            })
        } else {
            val ordered = buildList {
                if (primarySource != null) add(primarySource)
                activeSources.forEach { src ->
                    if (src.sourceId != primarySource?.sourceId) add(src)
                }
            }
            ordered.forEachIndexed { index, src ->
                addInfoCard(src, highlight = index == 0)
            }
        }

        dialog.setContentView(root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.show()
    }

    private fun formatTimestamp(ms: Long): String = try {
        SimpleDateFormat("HH:mm:ss • MMM d", Locale.getDefault()).format(Date(ms))
    } catch (_: Exception) {
        "--"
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
}
