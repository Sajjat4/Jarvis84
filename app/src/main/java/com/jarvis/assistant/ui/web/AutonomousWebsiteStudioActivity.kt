package com.jarvis.assistant.ui.web

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.tabs.TabLayout
import com.jarvis.assistant.automation.web.AutonomousWebsiteEngine
import com.jarvis.assistant.automation.web.MarketingCampaignEngine
import com.jarvis.assistant.databinding.ActivityAutonomousWebsiteStudioBinding
import com.jarvis.assistant.ui.video.VideoCreationStudioActivity
import kotlinx.coroutines.launch
import java.io.File

class AutonomousWebsiteStudioActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TOPIC = "extra_website_topic"
        const val EXTRA_CATEGORY = "extra_website_category"
        const val EXTRA_AUTO_GENERATE = "extra_website_auto_generate"

        fun start(
            context: Context,
            topic: String? = null,
            category: String? = null,
            autoGenerate: Boolean = false
        ) {
            val intent = Intent(context, AutonomousWebsiteStudioActivity::class.java).apply {
                if (!topic.isNullOrBlank()) putExtra(EXTRA_TOPIC, topic)
                if (!category.isNullOrBlank()) putExtra(EXTRA_CATEGORY, category)
                putExtra(EXTRA_AUTO_GENERATE, autoGenerate)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    private lateinit var binding: ActivityAutonomousWebsiteStudioBinding
    private lateinit var websiteEngine: AutonomousWebsiteEngine
    private lateinit var marketingEngine: MarketingCampaignEngine

    private var currentProject: AutonomousWebsiteEngine.WebsiteProject? = null
    private var currentCampaign: MarketingCampaignEngine.MarketingCampaign? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAutonomousWebsiteStudioBinding.inflate(layoutInflater)
        setContentView(binding.root)

        websiteEngine = AutonomousWebsiteEngine(this)
        marketingEngine = MarketingCampaignEngine(this)

        setupToolbar()
        setupWebView()
        setupTabs()
        setupButtons()

        val incomingTopic = intent.getStringExtra(EXTRA_TOPIC)
        val incomingCategory = intent.getStringExtra(EXTRA_CATEGORY)
        val autoGenerate = intent.getBooleanExtra(EXTRA_AUTO_GENERATE, false)

        if (!incomingTopic.isNullOrBlank()) {
            binding.etTopic.setText(incomingTopic)
        }

        if (incomingCategory != null) {
            selectCategoryChip(incomingCategory)
        }

        if (autoGenerate || !incomingTopic.isNullOrBlank()) {
            triggerGeneration()
        } else {
            // Default sample generation
            triggerGeneration()
        }
    }

    private fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener {
            finish()
        }
    }

    private fun setupWebView() {
        binding.webViewPreview.apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {}
        }
    }

    private fun setupTabs() {
        binding.tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                when (tab?.position) {
                    0 -> {
                        binding.layoutPreview.visibility = View.VISIBLE
                        binding.layoutMarketing.visibility = View.GONE
                        binding.layoutCode.visibility = View.GONE
                    }
                    1 -> {
                        binding.layoutPreview.visibility = View.GONE
                        binding.layoutMarketing.visibility = View.VISIBLE
                        binding.layoutCode.visibility = View.GONE
                    }
                    2 -> {
                        binding.layoutPreview.visibility = View.GONE
                        binding.layoutMarketing.visibility = View.GONE
                        binding.layoutCode.visibility = View.VISIBLE
                    }
                }
            }

            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })
    }

    private fun setupButtons() {
        binding.btnGenerateWebsite.setOnClickListener {
            triggerGeneration()
        }

        binding.btnOpenInBrowser.setOnClickListener {
            val project = currentProject ?: return@setOnClickListener
            try {
                val localPath = project.localFilePath
                val intent = if (!localPath.isNullOrBlank() && File(localPath).exists()) {
                    val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", File(localPath))
                    Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "text/html")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                } else {
                    Intent(Intent.ACTION_VIEW, Uri.parse(project.previewUrl)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                startActivity(intent)
            } catch (e: Exception) {
                Toast.makeText(this, "Could not open browser: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnShareWebsite.setOnClickListener {
            val project = currentProject ?: return@setOnClickListener
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "${project.title} — Website")
                putExtra(Intent.EXTRA_TEXT, "Check out my new website '${project.title}' created autonomously with JARVIS AI!\n\nLocal File: ${project.localFilePath ?: "Generated"}")
            }
            startActivity(Intent.createChooser(shareIntent, "Share Website"))
        }

        binding.btnCopySocialPost.setOnClickListener {
            val post = currentCampaign?.socialPosts?.facebookPost ?: return@setOnClickListener
            copyToClipboard("Facebook Launch Post", post)
        }

        binding.btnCopySeo.setOnClickListener {
            val campaign = currentCampaign ?: return@setOnClickListener
            val text = "Title: ${campaign.seoTitle}\nDescription: ${campaign.seoDescription}\nKeywords: ${campaign.seoKeywords.joinToString(", ")}"
            copyToClipboard("SEO Metadata", text)
        }

        binding.btnCopyCode.setOnClickListener {
            val html = currentProject?.htmlContent ?: return@setOnClickListener
            copyToClipboard("HTML Source Code", html)
        }

        binding.btnMakePromoVideo.setOnClickListener {
            val project = currentProject ?: return@setOnClickListener
            val campaign = currentCampaign
            val script = campaign?.promoVideoScript?.fullVoiceoverScript
            VideoCreationStudioActivity.start(
                context = this,
                topic = "Promotional Video for ${project.title}",
                script = script,
                durationSec = 60,
                language = "bn",
                autoRun = true
            )
        }
    }

    private fun selectCategoryChip(cat: String) {
        val catLower = cat.lowercase()
        when {
            catLower.contains("portfolio") -> binding.chipPortfolio.isChecked = true
            catLower.contains("video") -> binding.chipVideo.isChecked = true
            catLower.contains("shop") || catLower.contains("commerce") -> binding.chipEcommerce.isChecked = true
            catLower.contains("saas") || catLower.contains("software") -> binding.chipSaas.isChecked = true
            else -> binding.chipAgency.isChecked = true
        }
    }

    private fun getSelectedCategory(): String {
        return when (binding.chipGroupCategory.checkedChipId) {
            binding.chipPortfolio.id -> "portfolio"
            binding.chipVideo.id -> "video"
            binding.chipEcommerce.id -> "ecommerce"
            binding.chipSaas.id -> "saas"
            else -> "agency"
        }
    }

    private fun triggerGeneration() {
        val topic = binding.etTopic.text?.toString()?.trim().orEmpty().ifBlank { "Nova AI Creative Agency" }
        val category = getSelectedCategory()

        binding.progressBar.visibility = View.VISIBLE
        binding.tvStatus.visibility = View.VISIBLE
        binding.tvStatus.text = "⚡ Generating modern website structure & layout..."
        binding.btnGenerateWebsite.isEnabled = false

        lifecycleScope.launch {
            try {
                // 1. Generate Website
                val project = websiteEngine.generateWebsite(topic, category)
                currentProject = project

                binding.tvStatus.text = "📢 Crafting multi-channel marketing campaign & video scripts..."

                // 2. Generate Marketing Campaign
                val campaign = marketingEngine.generateCampaign(topic, "Category: $category")
                currentCampaign = campaign

                // 3. Update UI
                binding.tvStatus.text = "✅ Website & Marketing campaign generated successfully!"
                binding.webViewPreview.loadDataWithBaseURL(null, project.htmlContent, "text/html", "UTF-8", null)
                binding.tvHtmlCode.text = project.htmlContent

                // Marketing elements
                binding.tvVideoScript.text = "🎬 Hook (0-5s): ${campaign.promoVideoScript.hookSeconds0to5}\n\n" +
                        "⚠️ Problem (5-15s): ${campaign.promoVideoScript.problemSeconds5to15}\n\n" +
                        "💡 Solution (15-40s): ${campaign.promoVideoScript.solutionSeconds15to40}\n\n" +
                        "🚀 Call to Action: ${campaign.promoVideoScript.callToActionSeconds40to60}"

                binding.tvFacebookPost.text = campaign.socialPosts.facebookPost

                binding.tvSeoData.text = "📌 SEO Title: ${campaign.seoTitle}\n\n" +
                        "📝 Meta Description: ${campaign.seoDescription}\n\n" +
                        "🏷️ Keywords: ${campaign.seoKeywords.joinToString(", ")}"

            } catch (e: Exception) {
                binding.tvStatus.text = "Error: ${e.message}"
            } finally {
                binding.progressBar.visibility = View.GONE
                binding.btnGenerateWebsite.isEnabled = true
            }
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText(label, text)
        clipboard.setPrimaryClip(clip)
        Toast.makeText(this, "$label copied to clipboard!", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        runCatching {
            binding.webViewPreview.apply {
                stopLoading()
                loadUrl("about:blank")
                clearHistory()
                removeAllViews()
                (parent as? android.view.ViewGroup)?.removeView(this)
                destroy()
            }
        }
        super.onDestroy()
    }
}
