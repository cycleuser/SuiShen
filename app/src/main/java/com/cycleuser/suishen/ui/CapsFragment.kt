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
import com.cycleuser.suishen.selftest.ModelSurvey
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
    private var surveyRunning = false

    /**
     * Set by `MainActivity` for `am start --ez selftest true`.
     *
     * Consumed in the setter, not only in `onViewCreated`: the app is `singleTask`,
     * so a script that starts it while it is already sitting on this tab never gets
     * a new view and never gets `onResume` either. The first version of this simply
     * set the flag, the flag was never read, and `make selftest` timed out waiting
     * for a report that had never started.
     */
    var autoSelfTest: Boolean = false
        set(value) {
            field = value
            if (value) runPending()
        }

    /** Same idea for `--ez survey true`: check every weight on the device. */
    var autoSurvey: Boolean = false
        set(value) {
            field = value
            if (value) runPending()
        }

    /** Start whatever the script asked for, if there is a view to report into. */
    private fun runPending() {
        if (_binding == null) return // onViewCreated picks it up instead
        if (autoSelfTest) {
            autoSelfTest = false
            binding.root.post { runSelfTest() }
        }
        if (autoSurvey) {
            autoSurvey = false
            binding.root.post { runSurvey() }
        }
    }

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
        row(binding.permBattery, R.string.caps_battery, binding.descBattery,
            R.string.caps_battery_desc, { Permissions.ignoresBatteryOptimisation(requireContext()) }) {
            Permissions.openBattery(requireActivity())
        }

        binding.testToolsButton.setOnClickListener { runToolTest() }
        binding.selftestButton.setOnClickListener { runSelfTest() }
        binding.surveyButton.setOnClickListener { runSurvey() }
        binding.logButton.setOnClickListener { showLog() }
        binding.statusHeader.setOnLongClickListener { showLog(); true }

        runPending()
    }

    override fun onResume() {
        super.onResume()
        refreshRows()
        refreshStatus()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        // A hidden tab is not paused and coming back does not run onResume, so the
        // permission rows - the whole point of this screen - are re-read here.
        // A grant usually happens by leaving for the system settings and coming
        // back, and that lands on whichever tab was last open.
        if (!hidden && isAdded) {
            refreshRows()
            refreshStatus()
        }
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
        binding.selftestOutput.text = getString(R.string.caps_checking_tools)
        val output = binding.selftestOutput
        viewLifecycleOwner.lifecycleScope.launch {
            val (verdict, detail) = withContext(Dispatchers.Default) { SelfTest.checkTools(prefs) }
            if (!isAdded) return@launch
            output.text = getString(R.string.caps_tools_report, verdict) + "\n$detail"
        }
    }

    /** Also invoked from `MainActivity` when started with `--ez selftest true`. */
    fun runSelfTest() {
        if (selfTestRunning) {
            toast(getString(R.string.caps_already_running))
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
            try {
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
                    toast(getString(R.string.selftest_saved, SelfTest.REPORT_NAME))
                }
            } finally {
                // Cleared whatever ends the run. It used to be cleared only when
                // the suite finished normally, so one interruption - a theme flip,
                // a cancelled view - left the button answering "already running"
                // forever on a screen where nothing was running at all.
                selfTestRunning = false
                if (isAdded && view != null) binding.selftestButton.isEnabled = true
            }
        }
    }

    /** Loads every GGUF in files/models in turn and reports how each one behaves. */
    fun runSurvey() {
        if (surveyRunning) {
            toast(getString(R.string.caps_already_running))
            return
        }
        surveyRunning = true
        binding.selftestOutput.isVisible = true
        binding.selftestOutput.text = getString(R.string.survey_running) + "\n"
        binding.surveyButton.isEnabled = false

        val context = requireContext().applicationContext
        val owner = viewLifecycleOwner
        owner.lifecycleScope.launch {
            try {
                val report = withContext(Dispatchers.Default) {
                    ModelSurvey.run(context, prefs) { row ->
                        owner.lifecycleScope.launch {
                            if (isAdded && view != null) {
                                binding.selftestOutput.append("[${row.verdict}] ${row.name}\n")
                            }
                        }
                    }
                }
                if (isAdded && view != null) {
                    binding.selftestOutput.text = report
                    toast(getString(R.string.survey_saved, ModelSurvey.REPORT_NAME))
                }
            } finally {
                surveyRunning = false
                if (isAdded && view != null) binding.surveyButton.isEnabled = true
            }
        }
    }

    private fun showLog() {
        val log = AppLog.asText().ifEmpty { getString(R.string.caps_log_empty) }
        binding.selftestOutput.isVisible = true
        binding.selftestOutput.text = log
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.caps_show_log)
            .setMessage(log.takeLast(4000))
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.caps_save_log_file) { _, _ ->
                val file: File = AppLog.dumpTo(requireContext())
                toast(getString(R.string.caps_log_saved, file.name))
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
