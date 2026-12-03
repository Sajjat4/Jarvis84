package com.jarvis.assistant.ui.settings

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.jarvis.assistant.R
import com.jarvis.assistant.automation.session.AvatarState
import com.jarvis.assistant.ui.agent.DynamicOverlayAvatarView

data class AvatarItem(
    val id: String,
    val name: String,
    val description: String = ""
)

class AvatarSelectionAdapter(
    private val avatars: List<AvatarItem>,
    private var selectedId: String,
    private val onAvatarSelected: (AvatarItem) -> Unit
) : RecyclerView.Adapter<AvatarSelectionAdapter.AvatarViewHolder>() {

    fun setSelected(id: String) {
        val previousSelected = selectedId
        selectedId = id
        val prevIndex = avatars.indexOfFirst { it.id.equals(previousSelected, ignoreCase = true) }
        val newIndex = avatars.indexOfFirst { it.id.equals(id, ignoreCase = true) }
        if (prevIndex >= 0) notifyItemChanged(prevIndex)
        if (newIndex >= 0) notifyItemChanged(newIndex)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AvatarViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_avatar_card, parent, false)
        return AvatarViewHolder(view)
    }

    override fun onBindViewHolder(holder: AvatarViewHolder, position: Int) {
        val item = avatars[position]
        holder.bind(item, item.id.equals(selectedId, ignoreCase = true))
    }

    override fun getItemCount(): Int = avatars.size

    inner class AvatarViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val card: MaterialCardView = itemView.findViewById(R.id.cardAvatarItem)
        private val previewView: DynamicOverlayAvatarView = itemView.findViewById(R.id.avatarPreviewView)
        private val tvTitle: TextView = itemView.findViewById(R.id.tvAvatarTitle)
        private val badgeSelected: FrameLayout = itemView.findViewById(R.id.badgeSelected)

        fun bind(item: AvatarItem, isSelected: Boolean) {
            tvTitle.text = item.name
            previewView.isSoundEnabled = false
            previewView.isStaticPreview = !isSelected
            previewView.avatarScaleFactor = 0.95f
            previewView.setAvatarStyle(item.id)
            previewView.setState(AvatarState.LISTENING)

            val context = itemView.context
            val tvAccent = android.util.TypedValue()
            context.theme.resolveAttribute(R.attr.themeAccent, tvAccent, true)
            val accentColor = if (tvAccent.data != 0) tvAccent.data else ContextCompat.getColor(context, R.color.accent_sapphire)

            val tvBorder = android.util.TypedValue()
            context.theme.resolveAttribute(R.attr.themeCardBorder, tvBorder, true)
            val normalBorderColor = if (tvBorder.data != 0) tvBorder.data else android.graphics.Color.parseColor("#263238")

            if (isSelected) {
                card.strokeColor = accentColor
                card.strokeWidth = (2.2f * context.resources.displayMetrics.density).toInt()
                card.setCardBackgroundColor(android.graphics.Color.argb(32, android.graphics.Color.red(accentColor), android.graphics.Color.green(accentColor), android.graphics.Color.blue(accentColor)))
                badgeSelected.visibility = View.VISIBLE
                tvTitle.setTextColor(accentColor)
            } else {
                card.strokeColor = normalBorderColor
                card.strokeWidth = (1.2f * context.resources.displayMetrics.density).toInt()
                val tvCardBg = android.util.TypedValue()
                context.theme.resolveAttribute(R.attr.themeCardBg, tvCardBg, true)
                card.setCardBackgroundColor(if (tvCardBg.data != 0) tvCardBg.data else android.graphics.Color.parseColor("#131B2E"))
                badgeSelected.visibility = View.GONE

                val tvText = android.util.TypedValue()
                context.theme.resolveAttribute(R.attr.themeTextPrimary, tvText, true)
                tvTitle.setTextColor(if (tvText.data != 0) tvText.data else android.graphics.Color.WHITE)
            }

            card.setOnClickListener {
                setSelected(item.id)
                onAvatarSelected(item)
            }
        }
    }
}
