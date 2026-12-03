package com.jarvis.assistant.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableString
import android.text.style.BackgroundColorSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.jarvis.assistant.data.model.ChatTurn
import com.jarvis.assistant.databinding.ItemNairaChatMessageBinding
import java.util.Locale

class JarvisChatAdapter(
    private val onEditUserMessage: ((String) -> Unit)? = null,
    private val onPlayAssistantMessage: ((String) -> Unit)? = null,
    private val onCopyFullTurn: ((ChatTurn) -> Unit)? = null
) : ListAdapter<ChatTurn, JarvisChatAdapter.MessageViewHolder>(DiffCallback) {

    private var highlightQuery: String = ""

    fun setSearchQuery(query: String) {
        val clean = query.trim()
        if (clean == highlightQuery) return
        highlightQuery = clean
        if (itemCount > 0) {
            notifyItemRangeChanged(0, itemCount, PAYLOAD_SEARCH_HIGHLIGHT)
        }
    }

    companion object DiffCallback : DiffUtil.ItemCallback<ChatTurn>() {
        private const val PAYLOAD_SEARCH_HIGHLIGHT = "payload_search_highlight"

        override fun areItemsTheSame(oldItem: ChatTurn, newItem: ChatTurn): Boolean = oldItem.id == newItem.id
        override fun areContentsTheSame(oldItem: ChatTurn, newItem: ChatTurn): Boolean = oldItem == newItem

        internal fun highlightText(rawText: String, query: String, isUserBubble: Boolean): CharSequence {
            if (query.isBlank() || rawText.isBlank()) return rawText
            val lowerRaw = rawText.lowercase(Locale.ROOT)
            val lowerQuery = query.lowercase(Locale.ROOT)
            var idx = lowerRaw.indexOf(lowerQuery)
            if (idx < 0) return rawText

            val span = SpannableString(rawText)
            val bgColor = if (isUserBubble) {
                Color.argb(135, 255, 235, 59)
            } else {
                Color.argb(95, 56, 189, 248)
            }
            while (idx >= 0) {
                val end = (idx + lowerQuery.length).coerceAtMost(rawText.length)
                span.setSpan(
                    BackgroundColorSpan(bgColor),
                    idx,
                    end,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                span.setSpan(
                    StyleSpan(Typeface.BOLD),
                    idx,
                    end,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                idx = lowerRaw.indexOf(lowerQuery, startIndex = end)
            }
            return span
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MessageViewHolder {
        val binding = ItemNairaChatMessageBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return MessageViewHolder(binding)
    }

    override fun onBindViewHolder(holder: MessageViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onBindViewHolder(holder: MessageViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_SEARCH_HIGHLIGHT) && payloads.size == 1) {
            holder.updateSearchHighlight(getItem(position))
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    inner class MessageViewHolder(
        private val binding: ItemNairaChatMessageBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun updateSearchHighlight(turn: ChatTurn) {
            if (turn.userTranscript.isNotBlank() && binding.layoutUserContainer.visibility == View.VISIBLE) {
                binding.tvUserMessage.text = highlightText(turn.userTranscript, highlightQuery, isUserBubble = true)
            }
            if (turn.jarvisResponse.isNotBlank() && binding.layoutAssistantContainer.visibility == View.VISIBLE) {
                binding.tvAssistantMessage.text = highlightText(turn.jarvisResponse, highlightQuery, isUserBubble = false)
            }
        }

        fun bind(turn: ChatTurn) {
            val context = binding.root.context

            binding.tvTurnMeta.text = "${turn.formattedTime} • ${turn.sourceLabel}"
            binding.btnTurnCopy.setOnClickListener {
                if (onCopyFullTurn != null) {
                    onCopyFullTurn.invoke(turn)
                } else {
                    val fullTurn = buildString {
                        if (turn.userTranscript.isNotBlank()) append("You: ").append(turn.userTranscript).append('\n')
                        if (turn.jarvisResponse.isNotBlank()) append("JARVIS: ").append(turn.jarvisResponse)
                    }.trim()
                    copyToClipboard(context, "Conversation turn", fullTurn)
                }
            }

            // User Bubble (keep native drag-to-select via textIsSelectable=true; copy button handles 1-tap full copy)
            if (turn.userTranscript.isNotBlank()) {
                binding.layoutUserContainer.visibility = View.VISIBLE
                binding.tvUserMessage.text = highlightText(turn.userTranscript, highlightQuery, isUserBubble = true)

                binding.btnUserCopy.setOnClickListener {
                    copyToClipboard(context, "User message", turn.userTranscript)
                }

                binding.btnUserEdit.setOnClickListener {
                    onEditUserMessage?.invoke(turn.userTranscript)
                }
            } else {
                binding.layoutUserContainer.visibility = View.GONE
            }

            // Assistant Bubble
            if (turn.jarvisResponse.isNotBlank()) {
                binding.layoutAssistantContainer.visibility = View.VISIBLE
                binding.tvAssistantMessage.text = highlightText(turn.jarvisResponse, highlightQuery, isUserBubble = false)

                binding.btnAssistantCopy.setOnClickListener {
                    copyToClipboard(context, "Jarvis response", turn.jarvisResponse)
                }

                binding.btnAssistantPlay.setOnClickListener {
                    if (onPlayAssistantMessage != null) {
                        onPlayAssistantMessage.invoke(turn.jarvisResponse)
                    } else {
                        Toast.makeText(context, "Playing response...", Toast.LENGTH_SHORT).show()
                    }
                }
            } else {
                binding.layoutAssistantContainer.visibility = View.GONE
            }
        }

        private fun copyToClipboard(context: Context, label: String, text: String) {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText(label, text)
            clipboard.setPrimaryClip(clip)
            Toast.makeText(context, "Copied to clipboard", Toast.LENGTH_SHORT).show()
        }
    }
}
