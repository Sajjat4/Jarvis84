package com.jarvis.assistant.ui.settings

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.data.social.FacebookFriendEntry
import com.jarvis.assistant.data.social.FacebookVaultData
import com.jarvis.assistant.data.social.SocialMediaDataParser
import com.jarvis.assistant.data.social.SocialMediaDataRepository
import com.jarvis.assistant.databinding.ActivitySocialMediaDataBinding
import com.jarvis.assistant.ui.home.MainActivity
import com.jarvis.assistant.util.ThemeManager

class SocialMediaDataActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySocialMediaDataBinding
    private val editableFriends = mutableListOf<FacebookFriendEntry>()

    private val importDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        try {
            val content = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (content.isBlank()) {
                Toast.makeText(this, "Selected file is empty.", Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            val parsed = SocialMediaDataParser.parseImportedTextOrJson(content)
            applyParsedImport(parsed, showToast = true)
        } catch (e: Exception) {
            Toast.makeText(this, "Could not read file: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivitySocialMediaDataBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ThemeManager.applyDynamicBackground(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            binding.topBar.updatePadding(top = sysBars.top + dp(10))
            binding.layoutBottomActions.updatePadding(bottom = sysBars.bottom + dp(8))
            v.updatePadding(left = sysBars.left, right = sysBars.right)
            insets
        }

        SocialMediaDataRepository.initialize(this)
        loadVaultIntoUi(SocialMediaDataRepository.getCurrent(this))
        setupListeners()
    }

    private fun loadVaultIntoUi(vault: FacebookVaultData) {
        binding.etOwnerName.setText(vault.accountOwnerName)
        binding.etOwnerIdentifier.setText(vault.accountEmailOrPhone)
        binding.etProfileUrl.setText(vault.profileUrl)
        binding.etPagesGroups.setText(vault.pagesOrGroups.joinToString(", "))
        binding.etCustomNotes.setText(vault.customNotes)

        editableFriends.clear()
        editableFriends.addAll(vault.friends)
        renderFriendChips()
        updateSubtitle(vault)
    }

    private fun setupListeners() {
        binding.btnBack.setOnClickListener { finish() }

        binding.btnImportFbFile.setOnClickListener {
            importDocumentLauncher.launch(arrayOf("application/json", "text/*", "*/*"))
        }

        binding.btnAutoDownloadGuide.setOnClickListener {
            saveCurrentVault(showToast = false)
            MaterialAlertDialogBuilder(this)
                .setTitle("Let JARVIS Download Facebook Data")
                .setMessage(
                    "Ask JARVIS aloud (or confirm below): 'Facebook থেকে আমার ডাটা ডাউনলোড করে দাও'।\n\n" +
                        "JARVIS will navigate Facebook Settings -> Accounts Center -> Download your information automatically. " +
                        "If Chrome opens with a different Facebook account, JARVIS will pause and ask if you want to log out and switch to your saved account first."
                )
                .setPositiveButton("Start JARVIS Voice Now") { _, _ ->
                    val intent = Intent(this, MainActivity::class.java).apply {
                        putExtra(MainActivity.EXTRA_START_SESSION_IF_DEAD, true)
                        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                    startActivity(intent)
                    finish()
                }
                .setNegativeButton("Close", null)
                .show()
        }

        binding.btnParseAndAdd.setOnClickListener {
            val raw = binding.etBulkPaste.text?.toString().orEmpty().trim()
            if (raw.isBlank()) {
                Toast.makeText(this, "Paste Facebook JSON or friend names first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val parsed = SocialMediaDataParser.parseImportedTextOrJson(raw)
            applyParsedImport(parsed, showToast = true)
            binding.etBulkPaste.setText("")
        }

        binding.btnAddFriend.setOnClickListener {
            val raw = binding.etAddSingleFriend.text?.toString().orEmpty().trim()
            if (raw.length < 2) {
                Toast.makeText(this, "Enter a valid friend name.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val parsed = SocialMediaDataParser.parseImportedTextOrJson(raw)
            if (parsed.friends.isNotEmpty()) {
                applyParsedImport(parsed, showToast = false)
                binding.etAddSingleFriend.setText("")
                Toast.makeText(this, "Added ${parsed.friends.first().name}", Toast.LENGTH_SHORT).show()
            } else {
                addOrMergeFriend(FacebookFriendEntry(name = raw))
                renderFriendChips()
                binding.etAddSingleFriend.setText("")
            }
        }

        binding.btnSaveVault.setOnClickListener {
            val saved = saveCurrentVault(showToast = true)
            updateSubtitle(saved)
        }

        binding.btnClearVault.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Clear Social Media Vault?")
                .setMessage("This will remove all saved Facebook account details and verified friend entries from JARVIS.")
                .setPositiveButton("Clear All") { _, _ ->
                    SocialMediaDataRepository.clearAll(this)
                    loadVaultIntoUi(FacebookVaultData())
                    Toast.makeText(this, "Social Media Vault cleared.", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun applyParsedImport(
        parsed: com.jarvis.assistant.data.social.ParsedFacebookImport,
        showToast: Boolean
    ) {
        if (parsed.detectedOwnerName.isNotBlank() && binding.etOwnerName.text.isNullOrBlank()) {
            binding.etOwnerName.setText(parsed.detectedOwnerName)
        }
        if (parsed.detectedOwnerIdentifier.isNotBlank() && binding.etOwnerIdentifier.text.isNullOrBlank()) {
            binding.etOwnerIdentifier.setText(parsed.detectedOwnerIdentifier)
        }
        if (parsed.detectedProfileUrl.isNotBlank() && binding.etProfileUrl.text.isNullOrBlank()) {
            binding.etProfileUrl.setText(parsed.detectedProfileUrl)
        }
        parsed.friends.forEach { addOrMergeFriend(it) }
        if (parsed.pagesOrGroups.isNotEmpty()) {
            val existingPages = binding.etPagesGroups.text?.toString().orEmpty()
                .split(',').map { it.trim() }.filter { it.isNotBlank() }
            val merged = (existingPages + parsed.pagesOrGroups).distinct()
            binding.etPagesGroups.setText(merged.joinToString(", "))
        }
        renderFriendChips()
        val saved = saveCurrentVault(showToast = false)
        updateSubtitle(saved)
        if (showToast) {
            Toast.makeText(
                this,
                parsed.summaryNote.ifBlank { "Saved ${parsed.friends.size} friend(s) into Vault." },
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun addOrMergeFriend(entry: FacebookFriendEntry) {
        val idx = editableFriends.indexOfFirst { it.name.equals(entry.name.trim(), ignoreCase = true) }
        if (idx >= 0) {
            val prev = editableFriends[idx]
            editableFriends[idx] = prev.copy(
                profileUrl = prev.profileUrl.ifBlank { entry.profileUrl },
                messengerHandle = prev.messengerHandle.ifBlank { entry.messengerHandle },
                notes = prev.notes.ifBlank { entry.notes }
            )
        } else {
            editableFriends.add(entry)
        }
    }

    private fun renderFriendChips() {
        binding.tvFriendsHeader.text = "VERIFIED FRIENDS (${editableFriends.size})"
        binding.chipGroupFriends.removeAllViews()
        for ((index, friend) in editableFriends.withIndex()) {
            val label = if (friend.messengerHandle.isNotBlank()) {
                "${friend.name} (${friend.messengerHandle})"
            } else {
                friend.name
            }
            val chip = Chip(this).apply {
                text = label
                isCloseIconVisible = true
                minHeight = dp(48)
                setOnCloseIconClickListener {
                    if (index in editableFriends.indices) {
                        editableFriends.removeAt(index)
                        renderFriendChips()
                    }
                }
                setOnClickListener {
                    if (index in editableFriends.indices) {
                        editableFriends.removeAt(index)
                        renderFriendChips()
                        Toast.makeText(context, "Removed ${friend.name}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            binding.chipGroupFriends.addView(chip)
        }
    }

    private fun saveCurrentVault(showToast: Boolean): FacebookVaultData {
        val current = SocialMediaDataRepository.getCurrent(this)
        val pagesList = binding.etPagesGroups.text?.toString().orEmpty()
            .split(',', '\n')
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

        val updated = current.copy(
            accountOwnerName = binding.etOwnerName.text?.toString().orEmpty().trim(),
            accountEmailOrPhone = binding.etOwnerIdentifier.text?.toString().orEmpty().trim(),
            profileUrl = binding.etProfileUrl.text?.toString().orEmpty().trim(),
            friends = editableFriends.toList(),
            pagesOrGroups = pagesList,
            customNotes = binding.etCustomNotes.text?.toString().orEmpty().trim()
        )
        SocialMediaDataRepository.save(this, updated)
        if (showToast) {
            Toast.makeText(
                this,
                "Saved Facebook Vault (${updated.friends.size} verified friends)",
                Toast.LENGTH_SHORT
            ).show()
        }
        return updated
    }

    private fun updateSubtitle(vault: FacebookVaultData) {
        val owner = vault.accountOwnerName.ifBlank { vault.accountEmailOrPhone }.ifBlank { "No account set" }
        binding.tvVaultStatusSubtitle.text = "$owner • ${vault.friends.size} verified friend(s)"
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
