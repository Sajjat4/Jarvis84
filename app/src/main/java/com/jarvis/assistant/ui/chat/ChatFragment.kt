package com.jarvis.assistant.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.databinding.FragmentChatBinding
import com.jarvis.assistant.ui.home.MainActivity
import com.jarvis.assistant.ui.home.MainViewModel
import com.jarvis.assistant.ui.settings.HandsFreeActivity
import com.jarvis.assistant.ui.settings.PersonaActivity
import com.jarvis.assistant.ui.video.VideoCreationStudioActivity
import com.jarvis.assistant.ui.web.AutonomousWebsiteStudioActivity
import com.jarvis.assistant.vision.ScreenSharePromptActivity
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.Locale

class ChatFragment : Fragment() {

    private var _binding: FragmentChatBinding? = null
    private val binding get() = _binding!!
    private val viewModel: MainViewModel get() = (requireActivity() as MainActivity).viewModel

    private var tts: TextToSpeech? = null
    private var isTtsReady = false
    private var lastRenderedTurnCount = 0

    private val chatAdapter = JarvisChatAdapter(
        onEditUserMessage = { text ->
            binding.etMessageInput.setText(text)
            binding.etMessageInput.setSelection(text.length)
            binding.etMessageInput.requestFocus()
        },
        onPlayAssistantMessage = { text ->
            speakAssistantMessage(text)
        },
        onCopyFullTurn = { turn ->
            val rawTurnText = JarvisApp.instance.chatRepository.buildRawTranscriptText(
                turnsToExport = listOf(turn),
                includeMetadata = true
            )
            copyTextToClipboard("JARVIS Turn Transcript", rawTurnText, "Turn transcript copied")
        }
    )

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentChatBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.root)

        // Setup Chat List
        binding.rvChatMessages.layoutManager = LinearLayoutManager(requireContext()).apply {
            stackFromEnd = true
        }
        binding.rvChatMessages.adapter = chatAdapter

        val basePaddingBottom = binding.root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            val targetBottom = if (imeVisible) {
                (12 * resources.displayMetrics.density).toInt()
            } else {
                basePaddingBottom
            }
            if (v.paddingBottom != targetBottom) {
                v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, targetBottom)
            }
            insets
        }

        // Send Message
        binding.btnSendMessage.setOnClickListener {
            sendMessage()
        }

        // Toggle SQLite Search Bar
        binding.btnChatSearch.setOnClickListener {
            toggleSearchBar()
        }

        binding.btnClearChatSearch.setOnClickListener {
            if (!binding.etChatSearch.text.isNullOrEmpty()) {
                binding.etChatSearch.text?.clear()
            } else {
                closeSearchBar()
            }
        }

        binding.etChatSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                viewModel.updateChatSearchQuery(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.etChatSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideKeyboard(binding.etChatSearch)
                true
            } else {
                false
            }
        }

        // New Chat / Clear
        binding.btnChatNew.setOnClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle("New Conversation")
                .setMessage("Start a new conversation and clear current SQLite history?")
                .setPositiveButton("New Chat") { _, _ ->
                    viewModel.updateChatSearchQuery("")
                    binding.etChatSearch.text?.clear()
                    JarvisApp.instance.chatRepository.clearHistory()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        // Copy Full Raw Transcript (or current filtered search results)
        binding.btnChatCopy.setOnClickListener {
            val activeTurns = viewModel.filteredChatTurns.value
            val query = viewModel.chatSearchQuery.value.trim()
            if (activeTurns.isEmpty()) {
                Toast.makeText(requireContext(), getString(R.string.no_transcript_to_copy), Toast.LENGTH_SHORT).show()
            } else {
                val transcript = viewModel.buildCopyableTranscript(activeTurns)
                val toastText = if (query.isNotEmpty()) {
                    getString(R.string.copied_filtered_transcript)
                } else {
                    getString(R.string.copied_full_transcript)
                }
                copyTextToClipboard("JARVIS Raw Transcript", transcript, toastText)
            }
        }

        // Open Full Selectable Raw Log Viewer (allows drag-selecting any portion across all turns or copying all)
        binding.chipRawTranscript.setOnClickListener {
            showRawTranscriptDialog()
        }

        // Back / Menu
        binding.btnChatMenu.setOnClickListener {
            (activity as? MainActivity)?.selectTab(MainActivity.TAB_HOME)
        }

        // Mode Chips
        binding.chipPersona.setOnClickListener {
            startActivity(Intent(requireContext(), PersonaActivity::class.java))
        }

        binding.chipMode.setOnClickListener {
            val modes = arrayOf(
                "Autonomous Execution Mode",
                "Smart Automation Browser",
                "Motion Video Studio",
                "Website & Marketing Studio",
                "Hands-Free Automation Setup"
            )
            AlertDialog.Builder(requireContext())
                .setTitle("Select Jarvis Action Mode")
                .setItems(modes) { _, which ->
                    when (which) {
                        0 -> {
                            val prefs = JarvisApp.instance.preferences
                            prefs.uninterruptedAutonomousMode = !prefs.uninterruptedAutonomousMode
                            val stateText = if (prefs.uninterruptedAutonomousMode) "Autonomous Execution ON" else "Standard Confirmation Mode"
                            Toast.makeText(requireContext(), stateText, Toast.LENGTH_SHORT).show()
                        }
                        1 -> com.jarvis.assistant.browser.JarvisBrowserActivity.start(requireContext())
                        2 -> VideoCreationStudioActivity.start(requireContext())
                        3 -> AutonomousWebsiteStudioActivity.start(requireContext())
                        4 -> startActivity(Intent(requireContext(), HandsFreeActivity::class.java))
                    }
                }
                .show()
        }

        binding.btnAttach.setOnClickListener {
            val actions = arrayOf(
                "Share Screen with Jarvis",
                "Open Smart Automation Browser",
                "Create Autonomous Video",
                "Create Website & Marketing"
            )
            AlertDialog.Builder(requireContext())
                .setTitle("Attach & Launch Tool")
                .setItems(actions) { _, which ->
                    when (which) {
                        0 -> ScreenSharePromptActivity.start(requireContext())
                        1 -> com.jarvis.assistant.browser.JarvisBrowserActivity.start(requireContext())
                        2 -> VideoCreationStudioActivity.start(requireContext())
                        3 -> AutonomousWebsiteStudioActivity.start(requireContext())
                    }
                }
                .show()
        }

        observeChatTurns()
    }

    private fun toggleSearchBar() {
        if (binding.cardSearchContainer.visibility == View.VISIBLE) {
            closeSearchBar()
        } else {
            binding.cardSearchContainer.visibility = View.VISIBLE
            binding.etChatSearch.requestFocus()
            val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(binding.etChatSearch, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun closeSearchBar() {
        binding.etChatSearch.text?.clear()
        viewModel.updateChatSearchQuery("")
        hideKeyboard(binding.etChatSearch)
        binding.cardSearchContainer.visibility = View.GONE
    }

    private fun hideKeyboard(target: View) {
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(target.windowToken, 0)
    }

    private fun showRawTranscriptDialog() {
        val activeTurns = viewModel.filteredChatTurns.value
        val query = viewModel.chatSearchQuery.value.trim()
        val rawTranscript = viewModel.buildCopyableTranscript(activeTurns)
        if (rawTranscript.isBlank()) {
            Toast.makeText(requireContext(), getString(R.string.no_transcript_to_copy), Toast.LENGTH_SHORT).show()
            return
        }

        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val tv = TextView(requireContext()).apply {
            text = rawTranscript
            setTextIsSelectable(true)
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setLineSpacing(4f, 1.15f)
            setPadding(pad, pad, pad, pad)
        }
        val scrollView = ScrollView(requireContext()).apply {
            addView(tv)
        }

        val title = if (query.isNotEmpty()) {
            "${getString(R.string.raw_transcript_dialog_title)} (${activeTurns.size})"
        } else {
            "${getString(R.string.raw_transcript_dialog_title)} (${activeTurns.size} turns)"
        }
        val copyLabel = if (query.isNotEmpty()) {
            getString(R.string.copy_filtered_transcript)
        } else {
            getString(R.string.copy_all_transcript)
        }

        AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setView(scrollView)
            .setPositiveButton(copyLabel) { _, _ ->
                copyTextToClipboard("JARVIS Raw Transcript", rawTranscript, getString(R.string.copied_full_transcript))
            }
            .setNegativeButton(getString(R.string.close_dialog), null)
            .show()
    }

    private fun copyTextToClipboard(label: String, text: String, toastMessage: String) {
        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(requireContext(), toastMessage, Toast.LENGTH_SHORT).show()
    }

    private fun speakAssistantMessage(text: String) {
        val clean = text.trim()
        if (clean.isBlank()) return
        if (tts == null) {
            tts = TextToSpeech(requireContext().applicationContext) { status ->
                isTtsReady = status == TextToSpeech.SUCCESS
                if (isTtsReady && isAdded) {
                    tts?.language = Locale.getDefault()
                    tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "chat_msg_${System.currentTimeMillis()}")
                }
            }
        } else if (isTtsReady) {
            tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "chat_msg_${System.currentTimeMillis()}")
        }
    }

    private fun sendMessage() {
        val text = binding.etMessageInput.text?.toString()?.trim() ?: ""
        if (text.isBlank()) return

        if (!JarvisConversationService.isServiceRunning()) {
            (activity as? MainActivity)?.handleMicOrOrbClick()
        }

        JarvisConversationService.sendTextMessage(text)
        binding.etMessageInput.text?.clear()
    }

    private fun observeChatTurns() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    viewModel.filteredChatTurns,
                    viewModel.chatSearchQuery
                ) { turns, query ->
                    turns to query
                }.collect { (turns, query) ->
                    val trimmedQuery = query.trim()
                    chatAdapter.setSearchQuery(trimmedQuery)

                    if (trimmedQuery.isNotEmpty()) {
                        binding.tvSearchMatchCount.visibility = View.VISIBLE
                        binding.tvSearchMatchCount.text = "${turns.size} found"
                    } else {
                        binding.tvSearchMatchCount.visibility = View.GONE
                    }

                    if (turns.isEmpty()) {
                        binding.tvChatEmptyState.visibility = View.VISIBLE
                        binding.tvChatEmptyState.text = if (trimmedQuery.isNotEmpty()) {
                            getString(R.string.no_search_matches)
                        } else {
                            getString(R.string.no_history)
                        }
                    } else {
                        binding.tvChatEmptyState.visibility = View.GONE
                    }

                    val lm = binding.rvChatMessages.layoutManager as? LinearLayoutManager
                    val lastVisiblePos = lm?.findLastVisibleItemPosition() ?: RecyclerView.NO_POSITION
                    val isNearBottom = lastRenderedTurnCount <= 0 ||
                        lastVisiblePos == RecyclerView.NO_POSITION ||
                        lastVisiblePos >= lastRenderedTurnCount - 2
                    val hasNewTurnAdded = turns.size > lastRenderedTurnCount
                    val shouldAutoScroll = turns.isNotEmpty() &&
                        trimmedQuery.isEmpty() &&
                        (hasNewTurnAdded || isNearBottom)
                    lastRenderedTurnCount = turns.size

                    chatAdapter.submitList(turns) {
                        if (shouldAutoScroll && turns.isNotEmpty()) {
                            binding.rvChatMessages.scrollToPosition(turns.size - 1)
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (_binding != null) {
            com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.root)
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null) {
            binding.root.visibility = View.VISIBLE
            com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.root)
        } else if (hidden && _binding != null) {
            binding.root.visibility = View.GONE
        }
    }

    override fun onDestroyView() {
        tts?.stop()
        tts?.shutdown()
        tts = null
        isTtsReady = false
        super.onDestroyView()
        _binding = null
    }
}
