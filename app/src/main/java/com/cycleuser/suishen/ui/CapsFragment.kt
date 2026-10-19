package com.cycleuser.suishen.ui

import android.os.Bundle
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.cycleuser.suishen.R
import com.cycleuser.suishen.agent.AgentRuntime
import com.cycleuser.suishen.control.SuiShenAccessibilityService
import com.cycleuser.suishen.control.SuiShenNotificationListener
import com.cycleuser.suishen.control.DeviceController
import com.cycleuser.suishen.databinding.FragmentCapsBinding
import com.cycleuser.suishen.selftest.SelfTest
import com.cycleuser.suishen.util.AppLog
import com.cycleuser.suishen.util.Prefs
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The permission dashboard.
 *
 * Every row is a real check against the system's own source of truth and taps
 * straight through to the page that fixes it, because on Android "grant
 * accessibility" is a five-step journey through Settings and users give up.
 */
class CapsFragment : Fragment() {

    private var _binding: FragmentCapsBinding? = null
    private val binding get() = _binding!!

    private lateinit var prefs: Prefs
    private var selfTestRunning = false

    /** Set by `MainActivity` for `am start --ez selftest true`; runs once the view exists. */
    var autoSelfTest: Boolean = false

    private class Row(val view: TextView, val label: Int, val check: () -> Boolean)

    private val rows = mutableListOf<Row>()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentCapsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        prefs = Prefs(requireContext())
        rows.clear()

        row(binding.permAccessibility, R.string.caps_accessibility, binding.descAccessibility,
            R.string.caps_accessibility_desc, { Permissions.accessibilityEnabled(requireContext()) }) {
            Permissions.openAccessibility(requireActivity())
        }
        row(binding.permNotifications, R.string.caps_notifications, binding.descNotifications,
            R.string.caps_notifications_desc, { Permissions.notificationListenerEnabled(requireContext()) }) {
            Permissions.openNotificationAccess(requireActivity())
        }
        row(binding.permOverlay, R.string.caps_overlay, binding.descOverlay,
            R.string.caps_overlay_desc, { Permissions.canDrawOverlays(requireContext()) }) {
            Permissions.openOverlay(requireActivity())
        }
        row(binding.permWrite, R.string.caps_write_settings, binding.descWrite,
            R.string.caps_write_settings_desc, { Permissions.canWriteSettings(requireContext()) }) {
            Permissions.openWriteSettings(requireActivity())
        }
        row(binding.permRuntime, R.string.caps_runtime, binding.descRuntime,
            R.string.caps_runtime_desc, { Permissions.missingRuntime(requireContext()).isEmpty() }) {
            Permissions.requestRuntime(requireActivity())
        }
        row(binding.permPolicy, R.string.caps_battery, binding.descBattery,
            R.string.caps_battery_desc, { Permissions.ignoresBatteryOptimisation(requireContext()) }) {
            Permissions.openBattery(requireActivity())
        }

        binding.testToolsButton.setOnClickListener { runToolTest() }
        binding.selftestButton.setOnClickListener { runSelfTest() }
        binding.logButton.setOnClickListener { showLog() }
        binding.statusHeader.setOnLongClickListener { showLog(); true }

        if (autoSelfTest) {
            autoSelfTest = false
            binding.root.post { runSelfTest() }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshRows()
        refreshStatus()
    }

    private fun row(
        view: TextView,
        label: Int,
        description: TextView,
        descriptionText: Int,
        check: () -> Boolean,
        fix: () -> Unit,
    ) {
        description.text = getString(descriptionText)
        rows += Row(view, label, check)
        view.setBackgroundResource(attrDrawable(android.R.attr.selectableItemBackground))
        view.setOnClickListener {
            if (check()) toast(getString(R.string.common_granted)) else fix()
        }
    }

    private fun refreshRows() {
        val grantedText = getString(R.string.common_granted)
        val missingText = getString(R.string.common_missing)
        for (row in rows) {
            val granted = row.check()
            row.view.text = buildString {
                append(getString(row.label))
                append(" — ")
                append(if (granted) grantedText else missingText)
                if (!granted) append("  (").append(getString(R.string.caps_tap_to_fix)).append(')')
            }
            row.view.setTextColor(
                resources.getColor(if (granted) R.color.cu_primary else R.color.cu_missing, null)
            )
        }
    }

    private fun refreshStatus() {
        val model = AgentRuntime.engine.facts
        binding.statusText.text = buildString {
            append("foreground service: ")
                .append(if (prefs.keepServiceRunning) "requested" else "off").append('\n')
            append("accessibility: ")
                .append(if (SuiShenAccessibilityService.isRunning) "live" else "not connected")
                .append('\n')
            append("notification listener: ")
                .append(if (SuiShenNotificationListener.isRunning) "live" else "not connected")
                .append('\n')
            append("screen: ")
                .append(DeviceController.screenSize().let { "${it.first}x${it.second}" })
                .append("  foreground=").append(DeviceController.foregroundPackage.ifEmpty { "-" })
                .append('\n')
            append("model: ").append(
                when {
                    AgentRuntime.engine.isLoaded ->
                        "${model.name.ifEmpty { model.desc.ifEmpty { "loaded" } }}" +
                            "  ctx=${model.nCtx}  vocab=${model.nVocab}"
                    prefs.modelPath != null -> "selected, not loaded yet"
                    else -> "none selected"
                }
            ).append('\n')
            append("engine: ").append(if (AgentRuntime.engine.isLoaded) "resident" else "unloaded")
                .append("  maxSteps=").append(prefs.maxSteps)
                .append("  maxTokens/step=").append(prefs.maxTokensPerStep)
                .append("  grammar=").append(prefs.useGrammar)
        }
    }

    private fun runToolTest() {
        binding.selftestOutput.isVisible = true
        binding.selftestOutput.text = "checking tools…"
        viewLifecycleOwner.lifecycleScope.launch {
            val (verdict, detail) = withContext(Dispatchers.Default) { SelfTest.checkTools(prefs) }
            binding.selftestOutput.text = "[$verdict] tool checks\n$detail"
        }
    }

    /** Also invoked from `MainActivity` when started with `--ez selftest true`. */
    fun runSelfTest() {
        if (selfTestRunning) {
            toast("a self-test is already running")
            return
        }
        selfTestRunning = true
        binding.selftestOutput.isVisible = true
        binding.selftestOutput.text = getString(R.string.selftest_running) + "\n"
        binding.selftestButton.isEnabled = false

        // The suite takes minutes and the user may walk away, rotate, or let the
        // screen lock. Every UI touch therefore checks that the view is still
        // there: the first version reached for viewLifecycleOwner from the step
        // callback and crashed the test run (and with it the report) when the
        // fragment had been torn down.
        val context = requireContext().applicationContext
        val owner = viewLifecycleOwner
        owner.lifecycleScope.launch {
            val report = withContext(Dispatchers.Default) {
                SelfTest.run(context, prefs) { step ->
                    owner.lifecycleScope.launch {
                        if (isAdded && view != null) {
                            binding.selftestOutput.append("[${step.verdict}] ${step.name}\n")
                        }
                    }
                }
            }
            if (isAdded && view != null) {
                binding.selftestOutput.append("\n$report")
                binding.selftestButton.isEnabled = true
                toast(getString(R.string.selftest_saved, SelfTest.REPORT_NAME))
            }
            selfTestRunning = false
        }
    }

    private fun showLog() {
        val log = AppLog.asText().ifEmpty { "(the log is empty)" }
        binding.selftestOutput.isVisible = true
        binding.selftestOutput.text = log
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.caps_show_log)
            .setMessage(log.takeLast(4000))
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton("Save to file") { _, _ ->
                val file: File = AppLog.dumpTo(requireContext())
                toast("saved ${file.name}")
            }
            .show()
    }

    private fun attrDrawable(attr: Int): Int {
        val value = TypedValue()
        requireContext().theme.resolveAttribute(attr, value, true)
        return value.resourceId
    }

    private fun toast(message: String) {
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        rows.clear()
        _binding = null
        super.onDestroyView()
    }
}
