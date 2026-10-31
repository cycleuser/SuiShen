package com.cycleuser.suishen.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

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

    /** The "did it hear me" card's ticker, stopped with the recording. */
    private var livePulse: Job? = null

    /** One live tail being transcribed while the recording continues. */
    private var chunkJob: Job? = null
    private var chunkInFlight = false
    private var transcribedAt = 0

    /** Words shown on the listening card from already-transcribed chunks. */
    private val partialWords = StringBuilder()

    /**
     * Coroutines that outlive the transcript: the sensory read takes most of a
     * minute, and it must survive a tab flip or a rebuilt view. Cancelled when
     * the fragment itself is destroyed, alongside [onDestroy].
     */
    private val senseScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate
    )

    /** A finished picture reading whose view died before the words landed. */
    private var pendingLookResult: String? = null

    /** [binding] without the crash: for code that runs while the view may be gone. */
    private fun bindingOrNull(): FragmentChatBinding? = _binding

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
        const val REQUEST_CAPTURE = 4712
        const val REQUEST_VIDEO = 4713

        /** Frames pulled from one recording; the small vision model eats one. */
        const val VIDEO_FRAMES = 5

        /** Cap on the recording the send button asks the camera app for. */
        const val VIDEO_SECONDS = 15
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
        binding.imageButton.setOnClickListener { pickVisual() }
        // Hold to go straight to the camera: the common case when the model
        // should look at what you have in hand right now.
        binding.imageButton.setOnLongClickListener {
            if (!gateEyes()) return@setOnLongClickListener true
            capturePhoto()
            true
        }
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
        consumePendingLook()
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
        // Checked before the box is emptied. Clearing first meant that with no
        // model selected, the message you had just typed was deleted and replaced
        // by a toast - the app ate your question.
        if (prefs.modelPath == null) {
            toast(getString(R.string.chat_need_model))
            (requireActivity() as? MainActivity)?.openTab(R.id.nav_models)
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

    /** The microphone.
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
            offerSenseModel(SenseEngine.Slot.EARS, fallback = { listenWithSystem() })
            return
        }
        val rec = recorder ?: AudioRecorder().also { recorder = it }
        // Reaching the 60 s cap ends the recording; without this the card sat
        // forever at "60 s" while the encoder thread had already stopped.
        rec.capReached = { _binding?.root?.post { finishRecording(rec) } }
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
                if (info.audio) {
                    if (!rec.start()) {
                        toast(getString(R.string.chat_mic_no_mic))
                        return@launch
                    }
                    binding.micButton.alpha = 1f
                    binding.micButton.setColorFilter(0xFFE53935.toInt())
                    startListeningLive()
                    toast(getString(R.string.chat_mic_listening))
                } else {
                    // The pair loads but its encoder has no ears; that is a model
                    // mismatch, not a crash, and it deserves an honest sentence.
                    offerSenseModel(SenseEngine.Slot.EARS, fallback = null)
                }
            } catch (t: Throwable) {
                AppLog.e("chat", "could not start listening", t)
                when (t) {
                    is SenseEngine.Missing -> offerSenseModel(t.slot, fallback = { listenWithSystem() })
                    else -> toast(t.message ?: getString(R.string.chat_mic_failed))
                }
            } finally {
                binding.micButton.isEnabled = true
                if (recorder?.isRecording != true) binding.micButton.alpha = 1f
            }
        }
    }

    private fun finishRecording(rec: AudioRecorder) {
        livePulse?.cancel()
        livePulse = null
        chunkJob?.cancel()
        chunkJob = null
        transcribedAt = 0
        val pcm = rec.stop()
        binding.micButton.clearColorFilter()
        binding.micButton.alpha = 0.4f
        if (pcm.isEmpty()) {
            binding.micButton.alpha = 1f
            _binding?.let { it.streamingCard.isVisible = false }
            toast(getString(R.string.chat_mic_silence))
            return
        }
        // The card's live words end here; the full transcription takes over. The
        // chunks were only ever an "it hears you" cue - the whole-utterance result
        // is the one kept, because chunks lose words that straddle boundaries.
        _binding?.let { it.streamingText.text = getString(R.string.chat_mic_working) }
        // Same app-lifetime as the picture read: a finished recording's words
        // must survive the view dying mid-transcription.
        senseJob = senseScope.launch {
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
                when (t) {
                    is kotlinx.coroutines.CancellationException -> throw t
                    else -> {
                        AppLog.e("chat", "transcription failed", t)
                        when (t) {
                            is SenseEngine.Missing -> offerSenseModel(t.slot, fallback = null)
                            else -> toast(t.message ?: getString(R.string.chat_mic_failed))
                        }
                    }
                }
            } finally {
                if (_binding != null) binding.streamingCard.isVisible = false
                if (_binding != null) binding.micButton.alpha = 1f
                voiceTurn = false
            }
        }
    }

    /**
     * The answer to "did it hear me?" while talking.
     *
     * One ticker shows elapsed seconds and the eased microphone level, and hands
     * every ~5 s tail of samples to the same on-device encoder, so words appear
     * while you are still speaking. A chunk takes the engine 10-15 s on this
     * phone, so the transcript trails the voice a little - it still proves the
     * pipe is listening far better than silence does, and the whole recording is
     * transcribed once more, in full, when the button is tapped again.
     */
    private fun startListeningLive() {
        partialWords.setLength(0)
        transcribedAt = 0
        chunkInFlight = false
        binding.streamingCard.isVisible = true
        binding.streamingText.text = getString(R.string.chat_listening)
        livePulse?.cancel()
        livePulse = senseScope.launch {
            val chunkSamples = 5 * 16000 // five seconds of 16 kHz mono
            while (recorder?.isRecording == true && _binding != null) {
                val rec = recorder ?: break
                val secs = rec.recordedSeconds.toInt()
                // One solid block per tenth of the eased peak; honest and steady.
                val blocks = (rec.amplitude() * 10).toInt().coerceIn(0, 10)
                val meter = "█".repeat(blocks) + if (blocks == 0) "▁" else ""
                val head = "● " + getString(R.string.chat_listening_with, secs) + "  " + meter +
                    '\n' + getString(R.string.chat_listening_hint)
                val heard = if (partialWords.isEmpty()) "" else
                    '\n' + getString(R.string.chat_heard_so_far, partialWords.toString().trim())
                binding.streamingText.text = head + heard
                // Hand the grown tail to the encoder, one slice at a time.
                if (!chunkInFlight && rec.totalSamples - transcribedAt >= chunkSamples) {
                    val pcm = rec.samplesSince(transcribedAt)
                    transcribedAt += pcm.size
                    chunkInFlight = true
                    chunkJob?.cancel()
                    chunkJob = senseScope.launch {
                        try {
                            val text = withContext(Dispatchers.IO) {
                                SenseEngine.transcribe(requireContext(), prefs, pcm, 16000)
                            }.text.trim()
                            if (text.isNotBlank()) {
                                if (partialWords.isNotEmpty()) partialWords.append(' ')
                                partialWords.append(text)
                            }
                        } catch (t: Throwable) {
                            if (t !is kotlinx.coroutines.CancellationException) {
                                AppLog.w("chat", "live chunk failed: ${t.message}")
                            }
                        } finally {
                            chunkInFlight = false
                        }
                    }
                }
                kotlinx.coroutines.delay(300)
            }
        }
    }

    /**
     * A sensory feature without its model asks instead of failing.
     *
     * The tap that just died was pointing at a real fix that exists in the app:
     * the Models tab can fetch the missing encoder in one tap. The dialog takes
     * you straight there; for hearing, using the system recogniser this once
     * stays an honest second choice.
     */
    private fun offerSenseModel(slot: SenseEngine.Slot, fallback: (() -> Unit)?) {
        if (!isAdded) return
        val (title, message) = if (slot == SenseEngine.Slot.EARS) {
            getString(R.string.chat_sense_ears_title) to getString(R.string.chat_sense_ears_body)
        } else {
            getString(R.string.chat_sense_eyes_title) to getString(R.string.chat_sense_eyes_body)
        }
        val builder = MaterialAlertDialogBuilder(requireContext())
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.chat_open_models) { _, _ ->
                (activity as? MainActivity)?.openTab(R.id.nav_models)
            }
            .setNegativeButton(android.R.string.cancel, null)
        if (fallback != null) {
            builder.setNeutralButton(R.string.chat_sense_fallback) { _, _ -> fallback() }
        }
        builder.show()
    }

    /**
     * Where the pixels come from.
     *
     * All three sources are the system's own components, so this app never needs
     * the camera permission: the system camera holds it, and one of its Uri grants
     * is all the app ever holds. The recording is capped at fifteen seconds, and a
     * video needs a frame picker because a small vision model reads one picture
     * at a time - it is a reader, not a camcorder analyst.
     */
    private fun pickVisual() {
        if (!gateEyes()) return
        val options = arrayOf(
            getString(R.string.chat_capture),
            getString(R.string.chat_record_video),
            getString(R.string.chat_pick_picture),
        )
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.chat_get_picture)
            .setItems(options) { dialog, which ->
                when (which) {
                    0 -> capturePhoto()
                    1 -> captureVideo()
                    else -> pickImage()
                }
                dialog.dismiss()
            }
            .show()
    }

    /** Gate before any camera/picker round trip, so failure is one dialog, not two. */
    private fun gateEyes(): Boolean {
        if (prefs.hasEyes) return true
        offerSenseModel(SenseEngine.Slot.EYES, fallback = null)
        return false
    }

    private var pendingCaptureFile: File? = null

    private fun capturePhoto() {
        val target = File(requireContext().cacheDir, "capture-${System.currentTimeMillis()}.jpg")
        val uri = androidx.core.content.FileProvider.getUriForFile(
            requireContext(), "${requireContext().packageName}.fileprovider", target,
        )
        pendingCaptureFile = target
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, uri)
        }
        runCatching { startActivityForResult(intent, REQUEST_CAPTURE) }
            .onFailure {
                pendingCaptureFile = null
                toast(getString(R.string.chat_camera_missing))
            }
    }

    private fun captureVideo() {
        // The duration cap stays; EXTRA_VIDEO_QUALITY is deliberately absent - on
        // this build the moto camera dies outright when it is set.
        val intent = Intent(MediaStore.ACTION_VIDEO_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_DURATION_LIMIT, VIDEO_SECONDS)
        }
        runCatching { startActivityForResult(intent, REQUEST_VIDEO) }
            .onFailure { toast(getString(R.string.chat_camera_missing)) }
    }

    /** One still of the recording, for the "which one should be read" picker. */
    private data class Frame(val bitmap: Bitmap, val atMs: Int)

    private fun extractFrames(context: Context, uri: Uri): List<Frame> = runCatching {
        val retriever = MediaMetadataRetriever()
        retriever.setDataSource(context, uri)
        val duration = retriever
            .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toIntOrNull() ?: 0
        val frames = mutableListOf<Frame>()
        if (duration <= 0) {
            retriever.getFrameAtTime(0)?.let { frames.add(Frame(it, 0)) }
        } else {
            for (i in 0 until VIDEO_FRAMES) {
                val atMs = ((i + 0.6f) / VIDEO_FRAMES * duration).toInt().coerceAtMost(duration - 1)
                val bmp = retriever.getFrameAtTime(
                    atMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST,
                )
                if (bmp != null) frames.add(Frame(bmp, atMs / 1000))
            }
        }
        retriever.release()
        frames
    }.getOrDefault(emptyList())

    /** The chosen frame goes down the same path as a picked picture. */
    private fun runLook(bitmap: Bitmap) {
        val context = requireContext()
        if (!prefs.hasEyes) {
            offerSenseModel(SenseEngine.Slot.EYES, fallback = null)
            return
        }
        // The read is an app-lifetime coroutine, not a view-lifetime one: the encode
        // takes most of a minute on this phone, and it once got cancelled mid-work
        // (the view died for its own reasons) and then crashed on its way out.
        // Losing sixty seconds of reading because of a tab flip is worse than the
        // extra care this costs.
        senseJob = senseScope.launch {
            showLookBusy(true)
            try {
                val result = withContext(Dispatchers.IO) {
                    SenseEngine.look(
                        context,
                        prefs,
                        bitmap,
                        context.getString(R.string.chat_image_instruction),
                    )
                }
                bitmap.recycle()
                if (result.text.isBlank()) {
                    toast(context.getString(R.string.chat_image_failed))
                } else if (_binding != null) {
                    appendToInput(result.text)
                } else {
                    // The view died while reading; hand the words over when it is
                    // rebuilt instead of dropping them.
                    pendingLookResult = result.text
                }
            } catch (t: Throwable) {
                when (t) {
                    is kotlinx.coroutines.CancellationException -> throw t
                    else -> {
                        bitmap.recycle()
                        AppLog.e("chat", "image reading failed", t)
                        when (t) {
                            is SenseEngine.Missing ->
                                if (_binding != null) offerSenseModel(t.slot, fallback = null)
                            else -> toast(t.message ?: context.getString(R.string.chat_video_read_failed))
                        }
                    }
                }
            } finally {
                showLookBusy(false)
            }
        }
    }

    private fun showLookBusy(busy: Boolean) {
        bindingOrNull()?.let {
            it.imageButton.isEnabled = !busy
            it.imageButton.alpha = if (busy) 0.4f else 1f
            it.streamingCard.isVisible = busy && true
            if (busy) it.streamingText.text = getString(R.string.chat_image_reading)
        }
    }

    /** Thumbnails of the recording; tapping one feeds it to the model. */
    private fun showFramePicker(frames: List<Frame>) {
        if (frames.isEmpty()) {
            toast(getString(R.string.chat_video_no_frames))
            return
        }
        val row = android.widget.LinearLayout(requireContext()).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setPadding(16, 8, 16, 8)
        }
        for (frame in frames) {
            val view = android.widget.ImageView(requireContext()).apply {
                setImageBitmap(frame.bitmap)
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                setBackgroundResource(attrDrawable(android.R.attr.selectableItemBackground))
                layoutParams = android.widget.LinearLayout.LayoutParams(160, 160).apply {
                    setMargins(8, 0, 8, 0)
                }
                setOnClickListener {
                    dialog?.dismiss()
                    dialog = null
                    runLook(frame.bitmap)
                }
            }
            row.addView(view)
        }
        dialog?.dismiss()
        dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.chat_frame_title)
            .setView(android.widget.ScrollView(requireContext()).apply { addView(row) })
            .setNegativeButton(android.R.string.cancel, null)
            .show()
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
     * Puts the words in the input box instead of sending them.
     *
     * Dictation that sends itself is how you end up with the agent acting on a
     * misheard sentence; leaving the text editable costs one tap and keeps the
     * user in charge.
     */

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

    /** Decodes one stored picture (picker, camera capture, or share) for the model. */
    private fun readImage(uri: Uri) {
        senseJob = senseScope.launch {
            val bitmap = withContext(Dispatchers.IO) { decode(uri) }
            if (bitmap == null) {
                toast(getString(R.string.chat_image_failed))
            } else {
                runLook(bitmap)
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
        val ok = resultCode == android.app.Activity.RESULT_OK
        when (requestCode) {
            REQUEST_IMAGE -> if (ok) data?.data?.let { readImage(it) }
            REQUEST_CAPTURE -> if (ok) {
                val file = pendingCaptureFile
                pendingCaptureFile = null
                if (file != null && file.isFile) {
                    readImage(androidx.core.content.FileProvider.getUriForFile(
                        requireContext(), "${requireContext().packageName}.fileprovider", file,
                    ))
                } else {
                    toast(getString(R.string.chat_image_failed))
                }
            }
            REQUEST_VIDEO -> if (ok) {
                data?.data?.let { uri ->
                    val context = requireContext()
                    senseJob = senseScope.launch {
                        val frames = withContext(Dispatchers.IO) {
                            extractFrames(context, uri)
                        }
                        if (_binding != null) showFramePicker(frames)
                    }
                }
            }
        }
    }

    private fun decode(uri: Uri): Bitmap? = runCatching {
        val source = ImageDecoder.createSource(requireContext().contentResolver, uri)
        ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
            decoder.isMutableRequired = false
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }.onFailure { AppLog.e("chat", "could not decode $uri", it) }.getOrNull()

    /** Theme attr → drawable id, for ripples built by hand (the frame thumbnails). */
    private fun attrDrawable(attr: Int): Int {
        val value = android.util.TypedValue()
        requireContext().theme.resolveAttribute(attr, value, true)
        return value.resourceId
    }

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

    private fun consumePendingLook() {
        val text = pendingLookResult ?: return
        if (view == null) return
        pendingLookResult = null
        view?.post { appendToInput(text) }
    }

    override fun onDestroyView() {
        dialog?.dismiss()
        dialog = null
        job = null
        livePulse?.cancel()
        livePulse = null
        chunkJob?.cancel()
        chunkJob = null
        // A recording must stop with the screen it belongs to; a finished read
        // must not - that is the whole point of senseScope.
        if (recorder?.isRecording == true) {
            senseJob?.cancel()
            senseJob = null
        }
        transcribedAt = 0
        recorder?.cancel()
        recorder = null
        _binding = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        senseScope.cancel()
        senseJob = null
        super.onDestroy()
    }
}
