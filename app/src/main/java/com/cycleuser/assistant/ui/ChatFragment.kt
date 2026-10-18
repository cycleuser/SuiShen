package com.cycleuser.assistant.ui

import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.cycleuser.assistant.R
import com.cycleuser.assistant.agent.AgentRuntime
import com.cycleuser.assistant.agent.AgentState
import com.cycleuser.assistant.databinding.FragmentChatBinding
import com.cycleuser.assistant.util.Prefs
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The conversation.
 *
 * Holds no state of its own: everything shown comes from [AgentRuntime] flows, so
 * closing the app, rotating the screen or switching tabs never loses a step.
 */
class ChatFragment : Fragment() {

    private var _binding: FragmentChatBinding? = null
    private val binding get() = _binding!!

    private lateinit var prefs: Prefs
    private lateinit var adapter: MessageAdapter
    private var job: Job? = null
    private var dialog: androidx.appcompat.app.AlertDialog? = null

    private val voiceLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val spoken = result.data
            ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()
            .orEmpty()
            .trim()
        if (spoken.isNotEmpty()) {
            binding.inputText.setText(spoken)
            send()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentChatBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        prefs = Prefs(requireContext())
        adapter = MessageAdapter { prefs.showToolCalls }

        binding.messages.layoutManager = LinearLayoutManager(requireContext())
        binding.messages.adapter = adapter

        binding.sendButton.setOnClickListener { send() }
        binding.stopButton.setOnClickListener { AgentRuntime.cancel() }
        binding.micButton.setOnClickListener { listen() }
        binding.inputText.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                send()
                true
            } else {
                false
            }
        }

        binding.toolbar.inflateMenu(R.menu.chat_menu)
        binding.toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_new_chat) {
                AgentRuntime.resetConversation()
                adapter.submitList(emptyList())
                toast(getString(R.string.chat_new_chat))
                true
            } else {
                false
            }
        }

        observe()
    }

    private fun observe() {
        val owner = viewLifecycleOwner
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    AgentRuntime.items.collect { list ->
                        adapter.submitList(list)
                        if (list.isNotEmpty()) scrollToBottom()
                    }
                }
                launch {
                    AgentRuntime.streaming.collect { text ->
                        binding.streamingCard.isVisible = text.isNotBlank()
                        binding.streamingText.text = text
                    }
                }
                launch {
                    AgentRuntime.state.collect { state -> render(state) }
                }
                launch {
                    AgentRuntime.statusLine.collect { line ->
                        val model = AgentRuntime.engine.facts
                        val name = model.name.ifEmpty {
                            model.desc.ifEmpty { "" }
                        }
                        binding.toolbar.subtitle = when {
                            name.isNotBlank() -> if (line.isBlank()) name else "$name • $line"
                            AgentRuntime.engine.isLoaded -> line
                            prefs.modelPath == null -> getString(R.string.chat_no_model)
                            else -> getString(R.string.chat_loading_model)
                        }
                    }
                }
                launch {
                    AgentRuntime.pendingConfirm.collect { request -> showConfirm(request) }
                }
            }
        }
    }

    private fun render(state: AgentState) {
        val busy = state == AgentState.THINKING || state == AgentState.ACTING ||
            state == AgentState.WAITING_USER
        binding.sendButton.isEnabled = !busy
        binding.micButton.isEnabled = !busy
        binding.inputLayout.isEnabled = !busy
        binding.stopButton.isVisible = busy
        binding.progress.isVisible = busy || state == AgentState.LOADING_MODEL
        binding.stopButton.text = when (state) {
            AgentState.THINKING -> getString(R.string.chat_thinking)
            AgentState.LOADING_MODEL -> getString(R.string.chat_loading_model)
            else -> getString(R.string.chat_stop)
        }
    }

    private fun showConfirm(request: com.cycleuser.assistant.agent.ConfirmRequest?) {
        dialog?.dismiss()
        dialog = null
        if (request == null) return
        dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.chat_confirm_title)
            .setMessage("${request.action}\n\n${request.detail}")
            .setCancelable(false)
            .setPositiveButton(R.string.chat_confirm_allow) { _, _ -> AgentRuntime.answerConfirm(true) }
            .setNegativeButton(R.string.chat_confirm_deny) { _, _ -> AgentRuntime.answerConfirm(false) }
            .show()
    }

    private fun send() {
        val text = binding.inputText.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        binding.inputText.setText("")
        if (prefs.modelPath == null) {
            toast(getString(R.string.chat_need_model))
            return
        }
        submit(text)
    }

    /** Also used by the bubble / `adb am start -e ask ...`. */
    fun submit(text: String) {
        if (AgentRuntime.busy) {
            toast("CycleUser is still working; stop it first.")
            return
        }
        job = viewLifecycleOwner.lifecycleScope.launch { AgentRuntime.send(text) }
        binding.inputText.setText("")
    }

    private fun listen() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.chat_mic))
        }
        runCatching { voiceLauncher.launch(intent) }
            .onFailure { toast("No speech recognition app available.") }
    }

    private fun scrollToBottom() {
        binding.messages.post {
            val count = adapter.itemCount
            if (count > 0) binding.messages.smoothScrollToPosition(count - 1)
        }
    }

    private fun toast(message: String) {
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        dialog?.dismiss()
        dialog = null
        job = null
        _binding = null
        super.onDestroyView()
    }
}
