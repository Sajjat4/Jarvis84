package com.jarvis.assistant.ui.offline

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.background.OfflineModelDownloadService
import com.jarvis.assistant.offline.AiRoutingMode
import com.jarvis.assistant.offline.DeviceRamTier
import com.jarvis.assistant.offline.InstalledOfflineAsset
import com.jarvis.assistant.offline.OfflineAssetCategory
import com.jarvis.assistant.offline.OfflineAssetDownloadState
import com.jarvis.assistant.offline.OfflineBrainRouter
import com.jarvis.assistant.offline.OfflineModelCatalog
import com.jarvis.assistant.offline.OfflineModelRepository
import com.jarvis.assistant.offline.OfflineModelSpec
import com.jarvis.assistant.offline.llm.OfflineLlmManager

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OfflineAiHubScreen(
    onBack: () -> Unit,
    onImportLocalFile: () -> Unit
) {
    val context = LocalContext.current
    val app = context.applicationContext as? JarvisApp
    val prefs = app?.preferences
    val listState = rememberLazyListState()

    val hwProfile = remember(context) { OfflineModelCatalog.inspectHardware(context) }
    val brainStatus by OfflineBrainRouter.brainStatus.collectAsState()
    val installedAssets by OfflineModelRepository.installedAssets.collectAsState()
    val downloadState by OfflineModelRepository.downloadState.collectAsState()

    val llmSpecs = remember(hwProfile) {
        OfflineModelCatalog.allModels
            .filter { it.category == OfflineAssetCategory.LLM_VLM }
            .sortedWith(compareByDescending<OfflineModelSpec> { it.ramTier == hwProfile.ramTier }.thenBy { it.approxSizeMb })
    }
    val sttSpecs = remember {
        OfflineModelCatalog.allModels.filter { it.category == OfflineAssetCategory.STT_WHISPER }
    }
    val ttsSpecs = remember {
        OfflineModelCatalog.allModels.filter { it.category == OfflineAssetCategory.TTS_NEURAL }
    }
    val customImportedAssets = remember(installedAssets) {
        val knownIds = OfflineModelCatalog.allModels.map { it.id }.toSet()
        installedAssets.filter { it.id !in knownIds }
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .testTag("offline_ai_hub_root"),
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.offline_hub_title_bn),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = stringResource(R.string.offline_hub_subtitle_bn),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("offline_hub_back_btn")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.desc_back_bn)
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 640.dp)
                    .fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // 1. Hardware Tier & Active Routing Banner
                item {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("hardware_tier_card"),
                        shape = RoundedCornerShape(22.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.42f)
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Memory,
                                    contentDescription = stringResource(R.string.offline_hw_ram_desc_bn),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = hwProfile.ramTier.labelBn,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = String.format(
                                            "মোট র‍্যাম: %.1f GB (ফ্রি: %.1f GB) • ফ্রি স্টোরেজ: %.1f GB",
                                            hwProfile.totalRamGb,
                                            hwProfile.availableRamGb,
                                            hwProfile.freeStorageGb
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = if (brainStatus.effectiveOfflineActive) {
                                    MaterialTheme.colorScheme.secondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = if (brainStatus.effectiveOfflineActive) Icons.Rounded.CloudOff else Icons.Rounded.CloudDone,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                    Text(
                                        text = brainStatus.statusDetailBn,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                            }
                        }
                    }
                }

                // 2. 3-State Routing Mode Switcher (অটো / অনলাইন / অফলাইন)
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "AI সংযোগ মোড",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        val modes = listOf(
                            AiRoutingMode.AUTO to "অটো সুইচ",
                            AiRoutingMode.FORCE_ONLINE to "অনলাইন",
                            AiRoutingMode.FORCE_OFFLINE to "অফলাইন"
                        )
                        SingleChoiceSegmentedButtonRow(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("routing_mode_selector")
                        ) {
                            modes.forEachIndexed { idx, (mode, label) ->
                                val tag = when (mode) {
                                    AiRoutingMode.AUTO -> "routing_mode_auto"
                                    AiRoutingMode.FORCE_ONLINE -> "routing_mode_online"
                                    AiRoutingMode.FORCE_OFFLINE -> "routing_mode_offline"
                                }
                                SegmentedButton(
                                    selected = brainStatus.routingMode == mode,
                                    onClick = {
                                        val updated = OfflineBrainRouter.setRoutingMode(context, mode)
                                        Toast.makeText(context, updated.statusDetailBn, Toast.LENGTH_SHORT).show()
                                    },
                                    shape = SegmentedButtonDefaults.itemShape(index = idx, count = modes.size),
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag(tag)
                                ) {
                                    Text(text = label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }

                // 3. Active Download / Archive Install Progress
                item {
                    AnimatedVisibility(visible = downloadState !is OfflineAssetDownloadState.Idle) {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("download_progress_card"),
                            shape = RoundedCornerShape(18.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f)
                            )
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                when (val st = downloadState) {
                                    is OfflineAssetDownloadState.Downloading -> {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text(
                                                text = "ডাউনলোড হচ্ছে: ${st.title} (${st.progressPercent}%)",
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.weight(1f)
                                            )
                                            IconButton(
                                                onClick = { OfflineModelDownloadService.cancelDownload(context) },
                                                modifier = Modifier
                                                    .minimumInteractiveComponentSize()
                                                    .testTag("cancel_download_btn")
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Close,
                                                    contentDescription = stringResource(R.string.desc_cancel_download_bn)
                                                )
                                            }
                                        }
                                        LinearProgressIndicator(
                                            progress = { (st.progressPercent / 100f).coerceIn(0f, 1f) },
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        Text(
                                            text = String.format("%.1f MB / %.1f MB", st.downloadedMb, st.totalMb),
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                    is OfflineAssetDownloadState.Installing -> {
                                        Text(
                                            text = "${st.title} — ${st.stageLabel}",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                    }
                                    is OfflineAssetDownloadState.Error -> {
                                        Text(
                                            text = st.message,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                    OfflineAssetDownloadState.Idle -> Unit
                                }
                            }
                        }
                    }
                }

                // 4. Local SAF File Import Button & Public Folder Notice
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilledTonalButton(
                            onClick = onImportLocalFile,
                            modifier = Modifier
                                .fillMaxWidth()
                                .minimumInteractiveComponentSize()
                                .testTag("import_local_model_btn"),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.FolderOpen,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "ফোন স্টোরেজ থেকে মডেল ইমপোর্ট (.litertlm / .gguf / .tar.bz2)",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            text = stringResource(R.string.offline_storage_downloads_hint_bn),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 4.dp)
                        )
                    }
                }

                // 5. Offline Gemma & Qwen LLM/VLM Section
                item {
                    SectionHeader(
                        icon = Icons.Rounded.Bolt,
                        title = "অফলাইন AI মডেল (Gemma ও Qwen)",
                        subtitle = "আপনার ফোনের র‍্যাম অনুযায়ী সঠিক মডেলটি বেছে নিন"
                    )
                }

                items(llmSpecs, key = { it.id }) { spec ->
                    val installed = installedAssets.firstOrNull { it.id == spec.id }
                    val isActive = installed != null && prefs?.activeOfflineLlmId == installed.id
                    OfflineAssetCard(
                        spec = spec,
                        installed = installed,
                        isActive = isActive,
                        isHardwareMatch = spec.ramTier == hwProfile.ramTier,
                        isBusy = downloadState is OfflineAssetDownloadState.Downloading ||
                            downloadState is OfflineAssetDownloadState.Installing,
                        onDownload = {
                            OfflineModelDownloadService.startDownload(context, spec.id)
                            Toast.makeText(
                                context,
                                context.getString(R.string.offline_download_started_toast_bn),
                                Toast.LENGTH_SHORT
                            ).show()
                        },
                        onActivate = {
                            installed?.let {
                                OfflineModelRepository.activateAsset(context, it.id)
                                Toast.makeText(context, "${it.title} সক্রিয় করা হয়েছে", Toast.LENGTH_SHORT).show()
                            }
                        },
                        onDelete = {
                            installed?.let {
                                OfflineModelRepository.deleteAsset(context, it.id)
                                Toast.makeText(context, "${it.title} মুছে ফেলা হয়েছে", Toast.LENGTH_SHORT).show()
                            }
                        }
                    )
                }

                // Custom Locally Imported Models (e.g. from SAF)
                if (customImportedAssets.isNotEmpty()) {
                    item {
                        SectionHeader(
                            icon = Icons.Rounded.FolderOpen,
                            title = "ইমপোর্ট করা লোকাল মডেল",
                            subtitle = "ডিভাইস থেকে যুক্ত মডেল বা ভয়েস প্যাক"
                        )
                    }
                    items(customImportedAssets, key = { it.id }) { asset ->
                        val isActive = when (asset.category) {
                            OfflineAssetCategory.LLM_VLM -> prefs?.activeOfflineLlmId == asset.id
                            OfflineAssetCategory.STT_WHISPER -> prefs?.activeOfflineSttId == asset.id
                            OfflineAssetCategory.TTS_NEURAL ->
                                prefs?.activeOfflineTtsBnId == asset.id || prefs?.activeOfflineTtsEnId == asset.id
                        }
                        CustomInstalledAssetCard(
                            asset = asset,
                            isActive = isActive,
                            onActivate = { OfflineModelRepository.activateAsset(context, asset.id) },
                            onDelete = { OfflineModelRepository.deleteAsset(context, asset.id) }
                        )
                    }
                }

                // 6. Zero-Beep Bilingual PCM STT (Whisper)
                item {
                    SectionHeader(
                        icon = Icons.Rounded.Mic,
                        title = "বিনা বিপে বাংলা+ইংরেজি PCM ভয়েস (STT)",
                        subtitle = "কিবোর্ড বা গুগল মাইক বিপ ছাড়াই সরাসরি কথা বুঝতে পারে"
                    )
                }

                items(sttSpecs, key = { it.id }) { spec ->
                    val installed = installedAssets.firstOrNull { it.id == spec.id }
                    val isActive = installed != null && prefs?.activeOfflineSttId == installed.id
                    OfflineAssetCard(
                        spec = spec,
                        installed = installed,
                        isActive = isActive,
                        isHardwareMatch = spec.ramTier == hwProfile.ramTier,
                        isBusy = downloadState is OfflineAssetDownloadState.Downloading ||
                            downloadState is OfflineAssetDownloadState.Installing,
                        onDownload = {
                            OfflineModelDownloadService.startDownload(context, spec.id)
                            Toast.makeText(
                                context,
                                context.getString(R.string.offline_download_started_toast_bn),
                                Toast.LENGTH_SHORT
                            ).show()
                        },
                        onActivate = { installed?.let { OfflineModelRepository.activateAsset(context, it.id) } },
                        onDelete = { installed?.let { OfflineModelRepository.deleteAsset(context, it.id) } }
                    )
                }

                // 7. Human-Like Streaming Neural TTS Packs
                item {
                    SectionHeader(
                        icon = Icons.Rounded.RecordVoiceOver,
                        title = "হিউম্যান-লাইক ন্যাচারাল অফলাইন ভয়েস (TTS)",
                        subtitle = "স্ট্রিমিং ক্লজ-বাই-ক্লজ স্বাভাবিক বাংলা ও ইংরেজি কণ্ঠ"
                    )
                }

                items(ttsSpecs, key = { it.id }) { spec ->
                    val installed = installedAssets.firstOrNull { it.id == spec.id }
                    val isActive = installed != null && (
                        prefs?.activeOfflineTtsBnId == installed.id ||
                            prefs?.activeOfflineTtsEnId == installed.id
                        )
                    OfflineAssetCard(
                        spec = spec,
                        installed = installed,
                        isActive = isActive,
                        isHardwareMatch = true,
                        isBusy = downloadState is OfflineAssetDownloadState.Downloading ||
                            downloadState is OfflineAssetDownloadState.Installing,
                        onDownload = {
                            OfflineModelDownloadService.startDownload(context, spec.id)
                            Toast.makeText(
                                context,
                                context.getString(R.string.offline_download_started_toast_bn),
                                Toast.LENGTH_SHORT
                            ).show()
                        },
                        onActivate = { installed?.let { OfflineModelRepository.activateAsset(context, it.id) } },
                        onDelete = { installed?.let { OfflineModelRepository.deleteAsset(context, it.id) } }
                    )
                }

                item { Spacer(modifier = Modifier.height(24.dp)) }
            }
        }
    }
}

@Composable
private fun SectionHeader(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(top = 6.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp)
        )
        Column {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun OfflineAssetCard(
    spec: OfflineModelSpec,
    installed: InstalledOfflineAsset?,
    isActive: Boolean,
    isHardwareMatch: Boolean,
    isBusy: Boolean,
    onDownload: () -> Unit,
    onActivate: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("model_card_${spec.id}"),
        shape = RoundedCornerShape(18.dp),
        border = if (isActive) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = spec.titleBn,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (spec.approxSizeMb >= 1000) {
                        String.format("%.1f GB", spec.approxSizeMb / 1024f)
                    } else {
                        "${spec.approxSizeMb} MB"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Text(
                text = spec.subtitleBn,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isHardwareMatch && spec.category == OfflineAssetCategory.LLM_VLM) {
                    BadgeChip(label = "প্রস্তাবিত")
                }
                if (spec.supportsVision) {
                    BadgeChip(label = "ভিশন", icon = Icons.Rounded.Visibility)
                }
                if (spec.supportsToolCalling) {
                    BadgeChip(label = "টুল কল", icon = Icons.Rounded.Bolt)
                }
                if (spec.category == OfflineAssetCategory.TTS_NEURAL) {
                    BadgeChip(label = "ন্যাচারাল কণ্ঠ", icon = Icons.Rounded.GraphicEq)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                when {
                    installed == null -> {
                        Button(
                            onClick = onDownload,
                            enabled = !isBusy,
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .testTag("download_btn_${spec.id}"),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CloudDownload,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("ডাউনলোড করুন")
                        }
                    }
                    isActive -> {
                        AssistChip(
                            onClick = {},
                            label = { Text("সক্রিয় মডেল") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            },
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = onDelete,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("delete_btn_${spec.id}")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteOutline,
                                contentDescription = stringResource(R.string.desc_delete_model_bn),
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                    else -> {
                        FilledTonalButton(
                            onClick = onActivate,
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .testTag("activate_btn_${spec.id}"),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("চালু করুন")
                        }
                        OutlinedButton(
                            onClick = onDelete,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("delete_btn_${spec.id}"),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteOutline,
                                contentDescription = stringResource(R.string.desc_delete_model_bn),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CustomInstalledAssetCard(
    asset: InstalledOfflineAsset,
    isActive: Boolean,
    onActivate: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("custom_asset_${asset.id}"),
        shape = RoundedCornerShape(16.dp),
        border = if (isActive) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = asset.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "${asset.family} • ${String.format("%.1f MB", asset.diskSizeMb)} • ${if (asset.supportsVision) "ভিশন + টেক্সট" else "টেক্সট/ভয়েস"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!isActive) {
                FilledTonalButton(
                    onClick = onActivate,
                    modifier = Modifier.minimumInteractiveComponentSize()
                ) {
                    Text("চালু")
                }
            } else {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = "সক্রিয়",
                    tint = MaterialTheme.colorScheme.primary
                )
            }
            IconButton(
                onClick = onDelete,
                modifier = Modifier.minimumInteractiveComponentSize()
            ) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = stringResource(R.string.desc_delete_model_bn),
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun BadgeChip(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                    tint = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                fontWeight = FontWeight.Medium
            )
        }
    }
}
