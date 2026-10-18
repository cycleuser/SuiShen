package com.cycleuser.assistant.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import com.cycleuser.assistant.BuildConfig
import com.cycleuser.assistant.R
import com.cycleuser.assistant.agent.AgentRuntime
import com.cycleuser.assistant.control.OverlayBubble
import com.cycleuser.assistant.databinding.FragmentSettingsBinding
import com.cycleuser.assistant.service.AgentService
import com.cycleuser.assistant.util.MemoryStore
import com.cycleuser.assistant.util.Prefs
import com.cycleuser.assistant.util.Speaker

/** Generation knobs, safety switches and the extra system prompt. */
class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    private lateinit var prefs: Prefs

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        prefs = Prefs(requireContext())
        load()

        binding.tempSlider.addOnChangeListener { _, value, _ ->
            binding.tempLabel.text = "${getString(R.string.settings_temperature)}  ${"%.2f".format(value)}"
        }
        binding.topKSlider.addOnChangeListener { _, value, _ ->
            binding.topKLabel.text = "${getString(R.string.settings_top_k)}  ${value.toInt()}"
        }

        binding.saveButton.setOnClickListener { save() }
        binding.resetButton.setOnClickListener {
            prefs.resetModelDefaults()
            load()
            toast(getString(R.string.settings_reset))
        }

        binding.ttsSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked) Speaker.init(requireContext()) else Speaker.stop()
        }
        binding.overlaySwitch.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                if (Permissions.canDrawOverlays(requireContext())) {
                    OverlayBubble.show(requireContext())
                } else {
                    toast("grant the floating bubble permission in the Control tab first")
                    binding.overlaySwitch.isChecked = false
                    Permissions.openOverlay(requireActivity())
                }
            } else {
                OverlayBubble.hide(requireContext())
            }
        }
        binding.serviceSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                // The foreground notification needs POST_NOTIFICATIONS on Android 13+.
                if (Permissions.missingRuntime(requireContext())
                        .contains(android.Manifest.permission.POST_NOTIFICATIONS)
                ) {
                    Permissions.requestRuntime(requireActivity())
                }
                AgentService.start(requireContext())
            } else {
                AgentService.stop(requireContext())
            }
        }
        binding.verboseSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.verboseLog = checked
        }

        binding.aboutText.text = buildString {
            append(getString(R.string.settings_about_body, BuildConfig.VERSION_NAME)).append("\n\n")
            append("applicationId: ").append(BuildConfig.APPLICATION_ID).append('\n')
            append("build: ").append(BuildConfig.BUILD_TYPE).append('\n')
            append("native: libcycleuser_llm.so ").append(
                if (com.cycleuser.assistant.llm.LlamaNative.loaded) "loaded" else "MISSING"
            ).append('\n')
            append("abi: ").append(android.os.Build.SUPPORTED_ABIS.joinToString(", ")).append('\n')
            append("remembered facts: ").append(MemoryStore.all().size)
        }
    }

    private fun load() {
        binding.ctxInput.setText(prefs.nCtx.toString())
        binding.threadsInput.setText(prefs.nThreads.toString())
        binding.batchInput.setText(prefs.nBatch.toString())
        binding.stepsInput.setText(prefs.maxSteps.toString())
        binding.tempSlider.value = prefs.temperature.coerceIn(0f, 1.5f)
        binding.tempLabel.text =
            "${getString(R.string.settings_temperature)}  ${"%.2f".format(prefs.temperature)}"
        binding.topKSlider.value = prefs.topK.coerceIn(0, 100).toFloat()
        binding.topKLabel.text = "${getString(R.string.settings_top_k)}  ${prefs.topK}"
        binding.grammarSwitch.isChecked = prefs.useGrammar
        binding.showToolsSwitch.isChecked = prefs.showToolCalls
        binding.confirmSwitch.isChecked = prefs.confirmRisky
        binding.commSwitch.isChecked = prefs.allowCommTools
        binding.ttsSwitch.isChecked = prefs.speakReplies
        binding.overlaySwitch.isChecked = prefs.overlayEnabled
        binding.serviceSwitch.isChecked = prefs.keepServiceRunning
        binding.verboseSwitch.isChecked = prefs.verboseLog
        binding.systemPromptInput.setText(prefs.systemPromptExtra)
    }

    private fun save() {
        val ctx = binding.ctxInput.text?.toString()?.toIntOrNull() ?: prefs.nCtx
        val threads = binding.threadsInput.text?.toString()?.toIntOrNull() ?: prefs.nThreads
        val batch = binding.batchInput.text?.toString()?.toIntOrNull() ?: prefs.nBatch
        val steps = binding.stepsInput.text?.toString()?.toIntOrNull() ?: prefs.maxSteps

        val modelChanged = ctx.coerceIn(512, 32768) != prefs.nCtx ||
            threads.coerceIn(0, 16) != prefs.nThreads ||
            batch.coerceIn(32, 4096) != prefs.nBatch

        prefs.nCtx = ctx.coerceIn(512, 32768)
        prefs.nThreads = threads.coerceIn(0, 16)
        prefs.nBatch = batch.coerceIn(32, 4096)
        prefs.maxSteps = steps.coerceIn(1, 24)
        prefs.temperature = binding.tempSlider.value
        prefs.topK = binding.topKSlider.value.toInt()
        prefs.useGrammar = binding.grammarSwitch.isChecked
        prefs.showToolCalls = binding.showToolsSwitch.isChecked
        prefs.confirmRisky = binding.confirmSwitch.isChecked
        prefs.allowCommTools = binding.commSwitch.isChecked
        prefs.speakReplies = binding.ttsSwitch.isChecked
        prefs.overlayEnabled = binding.overlaySwitch.isChecked
        prefs.keepServiceRunning = binding.serviceSwitch.isChecked
        prefs.verboseLog = binding.verboseSwitch.isChecked
        prefs.systemPromptExtra = binding.systemPromptInput.text?.toString().orEmpty().trim()

        AgentRuntime.refreshTools()
        if (modelChanged) {
            // Context size and thread count are baked in at load time.
            AgentRuntime.unload()
        }
        toast(getString(R.string.settings_saved))
    }

    private fun toast(message: String) {
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
