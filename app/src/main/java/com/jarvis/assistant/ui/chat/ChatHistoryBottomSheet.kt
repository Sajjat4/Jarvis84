package com.jarvis.assistant.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.data.model.ChatTurn
import com.jarvis.assistant.databinding.SheetChatHistoryBinding
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class ChatHistoryBottomSheet : BottomSheetDialogFragment() {

    private var _binding: SheetChatHistoryBinding? = null
    private val binding get() = _binding!!

    private val searchQuery = MutableStateFlow("")
    private var latestDisplayedTurns: List<ChatTurn> = emptyList()

    private val adapter = ChatAdapter { turn ->
        val raw = JarvisApp.instance.chatRepository.buildRawTranscriptText(listOf(turn), includeMetadata = true)
        copyToClipboard("JARVIS Turn Transcript", raw, "Turn transcript copied")
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = SheetChatHistoryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.rvChatHistory.layoutManager = LinearLayoutManager(requireContext()).apply {
            stackFromEnd = true
        }
        binding.rvChatHistory.adapter = adapter

        val chatRepo = JarvisApp.instance.chatRepository

        binding.etHistorySearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString().orEmpty()
                searchQuery.value = q
                binding.btnClearHistorySearch.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.btnClearHistorySearch.setOnClickListener {
            binding.etHistorySearch.text?.clear()
        }

        binding.btnCopyAllHistory.setOnClickListener {
            if (latestDisplayedTurns.isEmpty()) {
                Toast.makeText(requireContext(), getString(R.string.no_transcript_to_copy), Toast.LENGTH_SHORT).show()
            } else {
                val raw = chatRepo.buildRawTranscriptText(latestDisplayedTurns, includeMetadata = true)
                copyToClipboard("JARVIS Raw Transcript", raw, getString(R.string.copied_full_transcript))
            }
        }

        binding.btnClearHistory.setOnClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle("Clear History")
                .setMessage("Are you sure you want to clear the conversation history?")
                .setPositiveButton("Clear") { _, _ ->
                    chatRepo.clearHistory()
                    binding.etHistorySearch.text?.clear()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                searchQuery
                    .debounce { q -> if (q.isBlank()) 0L else 80L }
                    .distinctUntilChanged()
                    .flatMapLatest { q -> chatRepo.searchTurnsFlow(q) }
                    .collect { turns ->
                        updateList(turns, searchQuery.value.trim())
                    }
            }
        }
    }

    private fun updateList(turns: List<ChatTurn>, query: String) {
        latestDisplayedTurns = turns
        adapter.setSearchQuery(query)
        if (turns.isEmpty()) {
            binding.tvEmptyHistory.visibility = View.VISIBLE
            binding.tvEmptyHistory.text = if (query.isNotEmpty()) {
                getString(R.string.no_search_matches)
            } else {
                getString(R.string.no_history)
            }
            binding.rvChatHistory.visibility = View.GONE
        } else {
            binding.tvEmptyHistory.visibility = View.GONE
            binding.rvChatHistory.visibility = View.VISIBLE
            adapter.submitList(turns) {
                if (query.isEmpty()) {
                    binding.rvChatHistory.scrollToPosition(turns.size - 1)
                }
            }
        }
    }

    private fun copyToClipboard(label: String, text: String, toastMessage: String) {
        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(requireContext(), toastMessage, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "ChatHistoryBottomSheet"
        fun newInstance() = ChatHistoryBottomSheet()
    }
}
