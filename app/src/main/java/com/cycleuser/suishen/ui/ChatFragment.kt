package com.cycleuser.suishen.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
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
import com.cycleuser.suishen.R
import com.cycleuser.suishen.agent.AgentRuntime
import com.cycleuser.suishen.agent.AgentState
import com.cycleuser.suishen.agent.ChatItem
import com.cycleuser.suishen.databinding.FragmentChatBinding
import com.cycleuser.suishen.llm.AudioRecorder
import com.cycleuser.suishen.llm.SenseEngine
import com.cycleuser.suishen.util.AppLog
import com.cycleuser.suishen.util.Prefs
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

    /** A picture shared into the app before this fragment had a view. */
    private var pendingImage: Uri? = null

    /** An `ask` extra that arrived before the view existed (assistant launches do this). */
    private var pendingAsk: String? = null

    /** Text another screen asked to place in the box before the view existed. */
    private var pendingPrefill: String? = null

    /** True when the current recording should be sent instead of inserted. */
    private var voiceTurn = false

    /** Kept between taps so a second tap can stop the same recording. */
    private var recorder: AudioRecorder? = null
    private var senseJob: Job? = null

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

    private companion object {
        /** Picked by hand because the photo picker's launcher registration does not
         *  survive a restored instance state, and it threw on the first tap after
         *  a crash. A document picker has no such state and needs no permission. */
        const val REQUEST_IMAGE = 4711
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
        adapter = MessageAdapter(
            showToolCalls = { prefs.showToolCalls },
            onLongPress = { item -> messageMenu(item) },
        )

        binding.messages.layoutManager = LinearLayoutManager(requireContext())
        binding.messages.adapter = adapter
        // Read-then-catch-up: while the answer streams, only a reader who is at
        // the bottom follows it. Anyone scrolled up stays put and gets the
        // jump-to-latest pill instead of an endless gentle yank.
        binding.messages.addOnScrollListener(object :
            androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) {
                updatePinnedState()
            }
        })
        binding.jumpLatest.setOnClickListener { binding.messages.smoothScrollToPosition(adapter.itemCount - 1) }
        binding.emptyOpenModels.setOnClickListener {
            (activity as? MainActivity)?.openTab(R.id.nav_models)
        }

        binding.chipMute.setOnClickListener { submit(getString(R.string.suggest_mute)) }
        binding.chipTimer.setOnClickListener { submit(getString(R.string.suggest_timer)) }
        binding.chipBattery.setOnClickListener { submit(getString(R.string.suggest_battery)) }
        binding.chipShelf.setOnClickListener {
            // Not a command: open the shelf and let the user pick a book.
            (activity as? MainActivity)?.openTab(R.id.nav_library)
        }

        binding.sendButton.setOnClickListener { send() }
        binding.stopButton.setOnClickListener { AgentRuntime.cancel() }
        binding.micButton.setOnClickListener { listen() }
        binding.micButton.setOnLongClickListener {
            // Hold to talk: the transcription is sent straight to the agent and the
            // answer is spoken. Tap still dictates into the box, so a long sentence
            // can be edited before it goes.
            voiceTurn = true
            listen()
            true
        }
        binding.imageButton.setOnClickListener { pickImage() }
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
        consumePendingImage()
        consumePendingAsk()
        consumePendingPrefill()
    }

    private fun observe() {
        val owner = viewLifecycleOwner
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    AgentRuntime.items.collect { list ->
                        adapter.submitList(list) {
                            // The commit callback runs after the diff settles, so
                            // itemCount is trustworthy and so is the scroll target.
                            if (pinnedToBottom) scrollToEnd()
                        }
                        // The suggestions are a first-run affordance; once there is
                        // a conversation they are just clutter above the input.
                        // Without a model even they cannot do anything, so the
                        // empty-state card takes over and points at Models.
                        val noModel = prefs.modelPath == null
                        binding.suggestions.isVisible = list.isEmpty() && !noModel
                        binding.emptyState.isVisible = list.isEmpty() && noModel
                        if (list.isNotEmpty()) updatePinnedState()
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
                    AgentRuntime.statusLine.collect { renderSubtitle() }
                }
                launch {
                    AgentRuntime.state.collect { renderSubtitle() }
                }
                launch {
                    AgentRuntime.pendingConfirm.collect { request -> showConfirm(request) }
                }
            }
        }
    }

    /**
     * The line under the title, and it has to say what is true right now. A model
     * that is selected but not loaded is not "loading": someone told otherwise
     * waits for a first token that will never arrive until they send a message.
     */
    private fun renderSubtitle() {
        val line = AgentRuntime.statusLine.value
        val model = AgentRuntime.engine.facts
        val name = model.name.ifEmpty { model.desc }
        binding.toolbar.subtitle = when {
            name.isNotBlank() -> if (line.isBlank()) name else "$name • $line"
            AgentRuntime.engine.isLoaded -> line
            prefs.modelPath == null -> getString(R.string.chat_no_model)
            AgentRuntime.state.value == AgentState.LOADING_MODEL ->
                getString(R.string.chat_loading_model)
            else -> getString(R.string.chat_model_not_loaded)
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
        // A stop affordance that reads "Thinking…" invites a tap that stops the
        // answer and reads as a bug; the label always says what pressing does.
        binding.stopButton.text = getString(R.string.chat_stop)
    }

    private fun showConfirm(request: com.cycleuser.suishen.agent.ConfirmRequest?) {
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
    fun submit(text: String, speak: Boolean = false) {
        if (view == null) {
            // The activity can start with an extra while this fragment is only half
            // built (the system's assistant launch does exactly that). Queue the
            // text instead of reaching for a lifecycle owner that does not exist.
            pendingAsk = text
            return
        }
        if (AgentRuntime.busy) {
            toast(getString(R.string.chat_busy))
            return
        }
        job = viewLifecycleOwner.lifecycleScope.launch { AgentRuntime.send(text, speak) }
        binding.inputText.setText("")
    }

    private fun consumePendingAsk() {
        val text = pendingAsk ?: return
        if (view == null) return
        pendingAsk = null
        view?.post { submit(text) }
    }

    /**
     * The microphone.
     *
     * With a sensory model installed this records here and transcribes here: the
     * samples go through AudioRecord into the encoder, and nothing leaves the
     * phone. Without one it falls back to the system recogniser, which is honest
     * but is exactly the dependency this feature exists to remove.
     *
     * Tap to start, tap to stop. The first tap pays for loading the model, which
     * is why the button goes busy and says so.
     */
    private fun listen() {
        val active = recorder
        if (active != null && active.isRecording) {
            finishRecording(active)
            return
        }
        if (!prefs.hasEars) {
            listenWithSystem()
            return
        }
        val rec = recorder ?: AudioRecorder().also { recorder = it }
        if (!rec.canRecord()) {
            toast(getString(R.string.chat_mic_no_mic))
            return
        }
        senseJob = viewLifecycleOwner.lifecycleScope.launch {
            binding.micButton.isEnabled = false
            binding.micButton.alpha = 0.4f
            try {
                val info = withContext(Dispatchers.IO) {
                    SenseEngine.ensureLoaded(requireContext(), prefs, SenseEngine.Slot.EARS)
                }
                if (!info.audio) {
                    toast(getString(R.string.chat_mic_model_deaf))
                    return@launch
                }
                if (!rec.start()) {
                    toast(getString(R.string.chat_mic_no_mic))
                    return@launch
                }
                binding.micButton.alpha = 1f
                binding.micButton.setColorFilter(0xFFE53935.toInt())
                toast(getString(R.string.chat_mic_listening))
            } catch (t: Throwable) {
                AppLog.e("chat", "could not start listening", t)
                toast(t.message ?: getString(R.string.chat_mic_failed))
            } finally {
                binding.micButton.isEnabled = true
                if (recorder?.isRecording != true) binding.micButton.alpha = 1f
            }
        }
    }

    private fun finishRecording(rec: AudioRecorder) {
        val pcm = rec.stop()
        binding.micButton.clearColorFilter()
        binding.micButton.alpha = 0.4f
        if (pcm.isEmpty()) {
            binding.micButton.alpha = 1f
            toast(getString(R.string.chat_mic_silence))
            return
        }
        senseJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    SenseEngine.transcribe(requireContext(), prefs, pcm, 16000)
                }
                if (result.text.isBlank()) {
                    toast(getString(R.string.chat_mic_nothing))
                } else if (voiceTurn) {
                    submit(result.text, speak = true)
                } else {
                    appendToInput(result.text)
                }
            } catch (t: Throwable) {
                AppLog.e("chat", "transcription failed", t)
                toast(t.message ?: getString(R.string.chat_mic_failed))
            } finally {
                binding.micButton.alpha = 1f
                voiceTurn = false
            }
        }
    }

    /** The old path, kept so the app is not useless before the model is installed. */
    private fun listenWithSystem() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.chat_mic))
        }
        runCatching { voiceLauncher.launch(intent) }
            .onFailure { toast(getString(R.string.chat_mic_no_system)) }
    }

    /**
     * Puts the words in the input box instead of sending them.
     *
     * Dictation that sends itself is how you end up with the agent acting on a
     * misheard sentence; leaving the text editable costs one tap and keeps the
     * user in charge.
     */
    /** Text placed in the box by another screen (the shelf), not sent. */
    /**
     * Long-press on a row: copy it, or quote it back into the input.
     *
     * Copying is the thing people actually want from a phone assistant - a paragraph
     * of a past paper, a list the model just made - and without it the only way to
     * move text out of the app is to select it by hand inside a bubble.
     */
    private fun messageMenu(item: ChatItem) {
        val text = when (item) {
            is ChatItem.User -> item.text
            is ChatItem.Agent -> item.text
            is ChatItem.Tool -> listOf(item.name, item.args, item.result)
                .filter { it.isNotBlank() }.joinToString("\n")
            is ChatItem.Note -> item.text
        }
        if (text.isBlank()) return
        val preview = text.replace('\n', ' ').trim().take(48)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(preview)
            .setItems(
                arrayOf(
                    getString(R.string.chat_copy),
                    getString(R.string.chat_quote),
                    getString(R.string.chat_share),
                ),
            ) { dialog, which ->
                when (which) {
                    0 -> copyText(text)
                    1 -> prefill(text.lines().joinToString("\n") { "> $it" } + "\n")
                    2 -> startActivity(
                        Intent(Intent.ACTION_SEND)
                            .setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, text)
                    )
                }
                dialog.dismiss()
            }
            .show()
    }

    private fun copyText(text: String) {
        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("SuiShen", text))
        toast(getString(R.string.chat_copied))
    }

    fun prefill(text: String) {
        if (view == null) {
            pendingPrefill = text
            return
        }
        appendToInput(text)
    }

    private fun consumePendingPrefill() {
        val text = pendingPrefill ?: return
        if (view == null) return
        pendingPrefill = null
        view?.post { appendToInput(text) }
    }

    private fun appendToInput(text: String) {
        val current = binding.inputText.text?.toString().orEmpty()
        val merged = when {
            current.isBlank() -> text
            text.isBlank() -> current
            else -> "$current $text"
        }
        binding.inputText.setText(merged)
        binding.inputText.setSelection(merged.length)
    }

    /**
     * Entry point for a picture shared into the app from another app.
     *
     * A share intent arrives while the fragment is being created, so the view may
     * not exist yet; the URI is queued and picked up once it does.
     */
    fun readSharedImage(uri: Uri) {
        pendingImage = uri
        consumePendingImage()
    }

    private fun consumePendingImage() {
        AppLog.i("share", "consume: pending=$pendingImage added=$isAdded view=${view != null}")
        val uri = pendingImage ?: return
        if (!isAdded || view == null) return
        pendingImage = null
        view?.post { readImage(uri) }
    }

    /** Decodes the picked picture and lets the sensory model read it. */
    private fun readImage(uri: Uri) {
        val context = requireContext()
        if (!prefs.hasEyes) {
            toast(getString(R.string.chat_image_needs_model))
            return
        }
        senseJob = viewLifecycleOwner.lifecycleScope.launch {
            binding.imageButton.isEnabled = false
            binding.imageButton.alpha = 0.4f
            binding.streamingCard.isVisible = true
            binding.streamingText.text = getString(R.string.chat_image_reading)
            try {
                val bitmap = withContext(Dispatchers.IO) { decode(uri) }
                if (bitmap == null) {
                    toast(getString(R.string.chat_image_failed))
                    return@launch
                }
                val result = withContext(Dispatchers.IO) {
                    SenseEngine.look(
                        context,
                        prefs,
                        bitmap,
                        getString(R.string.chat_image_instruction),
                    )
                }
                bitmap.recycle()
                if (result.text.isBlank()) {
                    toast(getString(R.string.chat_image_failed))
                } else {
                    appendToInput(result.text)
                }
            } catch (t: Throwable) {
                AppLog.e("chat", "image reading failed", t)
                toast(t.message ?: getString(R.string.chat_image_failed))
            } finally {
                binding.streamingCard.isVisible = false
                binding.imageButton.isEnabled = true
                binding.imageButton.alpha = 1f
            }
        }
    }

    private fun pickImage() {
        val intent = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            // The platform photo picker: one handler, no permission, no resolver
            // sheet asking which file manager to use.
            Intent(android.provider.MediaStore.ACTION_PICK_IMAGES).setType("image/*")
        } else {
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
            }
        }
        runCatching { startActivityForResult(intent, REQUEST_IMAGE) }
            .onFailure { toast(getString(R.string.chat_image_failed)) }
    }

    @Deprecated("startActivityForResult keeps the picker independent of the state restore")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_IMAGE && resultCode == android.app.Activity.RESULT_OK) {
            data?.data?.let { readImage(it) }
        }
    }

    private fun decode(uri: Uri): Bitmap? = runCatching {
        val source = ImageDecoder.createSource(requireContext().contentResolver, uri)
        ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
            decoder.isMutableRequired = false
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }.onFailure { AppLog.e("chat", "could not decode $uri", it) }.getOrNull()

    private fun scrollToEnd() {
        binding.messages.post {
            val count = adapter.itemCount
            if (count > 0) {
                binding.messages.smoothScrollToPosition(count - 1)
                binding.jumpLatest.isVisible = false
            }
        }
    }

    /** True while the transcript is scrolled to (or within sight of) the last row. */
    private var pinnedToBottom = true

    private fun updatePinnedState() {
        if (_binding == null) return
        pinnedToBottom = !binding.messages.canScrollVertically(1)
        val showJump = !pinnedToBottom && adapter.itemCount > 0
        binding.jumpLatest.isVisible = showJump
    }

    private fun toast(message: String) {
        if (!isAdded) return
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        dialog?.dismiss()
        dialog = null
        job = null
        senseJob?.cancel()
        senseJob = null
        recorder?.cancel()
        recorder = null
        _binding = null
        super.onDestroyView()
    }
}
