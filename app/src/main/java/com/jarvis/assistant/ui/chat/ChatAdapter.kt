package com.jarvis.assistant.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.jarvis.assistant.data.model.ChatTurn
import com.jarvis.assistant.databinding.ItemChatTurnBinding

class ChatAdapter(
    private val onCopyTurn: ((ChatTurn) -> Unit)? = null
) : ListAdapter<ChatTurn, ChatAdapter.ChatViewHolder>(DiffCallback) {

    private var highlightQuery: String = ""

    fun setSearchQuery(query: String) {
        val clean = query.trim()
        if (clean == highlightQuery) return
        highlightQuery = clean
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChatViewHolder {
        val binding = ItemChatTurnBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ChatViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ChatViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ChatViewHolder(private val binding: ItemChatTurnBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(turn: ChatTurn) {
            binding.tvTimestamp.text = "${turn.formattedFullTimestamp} • ${turn.sourceLabel}"

            if (turn.userTranscript.isNotBlank()) {
                binding.boxUserMessage.visibility = View.VISIBLE
                binding.tvUserTranscript.text = JarvisChatAdapter.highlightText(
                    turn.userTranscript,
                    highlightQuery,
                    isUserBubble = false
                )
            } else {
                binding.boxUserMessage.visibility = View.GONE
            }

            if (turn.jarvisResponse.isNotBlank()) {
                binding.boxJarvisMessage.visibility = View.VISIBLE
                binding.tvJarvisResponse.text = JarvisChatAdapter.highlightText(
                    turn.jarvisResponse,
                    highlightQuery,
                    isUserBubble = false
                )
            } else {
                binding.boxJarvisMessage.visibility = View.GONE
            }

            binding.btnCopyTurnHistory.setOnClickListener {
                if (onCopyTurn != null) {
                    onCopyTurn.invoke(turn)
                } else {
                    val context = binding.root.context
                    val fullTurn = buildString {
                        if (turn.userTranscript.isNotBlank()) append("You: ").append(turn.userTranscript).append('\n')
                        if (turn.jarvisResponse.isNotBlank()) append("JARVIS: ").append(turn.jarvisResponse)
                    }.trim()
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Conversation turn", fullTurn))
                    Toast.makeText(context, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    companion object DiffCallback : DiffUtil.ItemCallback<ChatTurn>() {
        override fun areItemsTheSame(oldItem: ChatTurn, newItem: ChatTurn): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: ChatTurn, newItem: ChatTurn): Boolean =
            oldItem == newItem
    }
}
