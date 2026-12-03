package com.jarvis.assistant.ui.settings

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.databinding.BottomSheetEdgeLightingSettingsBinding
import java.util.Locale
import kotlin.math.roundToInt

class EdgeLightingSettingsBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetEdgeLightingSettingsBinding? = null
    private val binding get() = _binding!!
    private val preferences by lazy { JarvisApp.instance.preferences }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetEdgeLightingSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Initial values
        val currentThickness = preferences.edgeLightingWidthDp.toFloat().coerceIn(1f, 6f)
        val currentGlow = preferences.edgeLightingGlowDepthDp.toFloat().coerceIn(2f, 16f)
        val currentBrightness = (preferences.edgeLightingBrightness * 100f).coerceIn(30f, 100f)
        val currentSpeed = preferences.edgeLightingSpeedMs.toFloat().coerceIn(1600f, 6000f)

        binding.sliderBorderThickness.value = currentThickness
        binding.tvBorderThicknessVal.text = String.format(Locale.US, "%.1f dp", currentThickness)

        binding.sliderGlowDepth.value = currentGlow
        binding.tvGlowDepthVal.text = "${currentGlow.toInt()} dp"

        binding.sliderBrightness.value = currentBrightness
        binding.tvBrightnessVal.text = "${currentBrightness.toInt()}%"

        binding.sliderSpeed.value = currentSpeed
        binding.tvSpeedVal.text = formatSpeedLabel(currentSpeed.toInt())

        // Slider listeners
        binding.sliderBorderThickness.addOnChangeListener { _, value, _ ->
            binding.tvBorderThicknessVal.text = String.format(Locale.US, "%.1f dp", value)
        }

        binding.sliderGlowDepth.addOnChangeListener { _, value, _ ->
            binding.tvGlowDepthVal.text = "${value.toInt()} dp"
        }

        binding.sliderBrightness.addOnChangeListener { _, value, _ ->
            binding.tvBrightnessVal.text = "${value.toInt()}%"
        }

        binding.sliderSpeed.addOnChangeListener { _, value, _ ->
            binding.tvSpeedVal.text = formatSpeedLabel(value.toInt())
        }

        // Test button
        binding.btnTestLighting.setOnClickListener {
            commitSettings()
            val overlay = JarvisConversationService.getSystemEdgeLightingOverlay()
            if (overlay != null) {
                overlay.show()
                overlay.refreshSettings()
                overlay.triggerNotificationSweep()
                Toast.makeText(requireContext(), "Displaying dynamic perimeter light for 5 seconds...", Toast.LENGTH_SHORT).show()
                binding.root.postDelayed({ overlay.hide() }, 5000L)
            } else {
                Toast.makeText(requireContext(), "Lighting active when you exit during voice/task sessions", Toast.LENGTH_SHORT).show()
            }
        }

        // Save button
        binding.btnSaveLighting.setOnClickListener {
            commitSettings()
            val overlay = JarvisConversationService.getSystemEdgeLightingOverlay()
            overlay?.refreshSettings()
            Toast.makeText(requireContext(), "Perimeter lighting settings saved", Toast.LENGTH_SHORT).show()
            dismiss()
        }
    }

    private fun formatSpeedLabel(ms: Int): String {
        return when {
            ms <= 2000 -> "Fast (${String.format(Locale.US, "%.1f", ms / 1000f)}s)"
            ms <= 3600 -> "Normal (${String.format(Locale.US, "%.1f", ms / 1000f)}s)"
            else -> "Smooth (${String.format(Locale.US, "%.1f", ms / 1000f)}s)"
        }
    }

    private fun commitSettings() {
        preferences.edgeLightingWidthDp = binding.sliderBorderThickness.value.roundToInt().coerceIn(1, 8)
        preferences.edgeLightingGlowDepthDp = binding.sliderGlowDepth.value.roundToInt().coerceIn(2, 20)
        preferences.edgeLightingBrightness = (binding.sliderBrightness.value / 100f).coerceIn(0.2f, 1.0f)
        preferences.edgeLightingSpeedMs = binding.sliderSpeed.value.roundToInt().coerceIn(1600, 7000)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
