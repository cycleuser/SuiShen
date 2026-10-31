package com.cycleuser.suishen.agent

import android.content.Context
import com.cycleuser.suishen.control.DeviceController
import com.cycleuser.suishen.control.SystemController
import com.cycleuser.suishen.llm.ChatMessage
import com.cycleuser.suishen.llm.ContextOverflowException
import com.cycleuser.suishen.llm.LlamaEngine
import com.cycleuser.suishen.llm.SamplingParams
import com.cycleuser.suishen.R
import com.cycleuser.suishen.util.AppLog
import com.cycleuser.suishen.util.MemoryStore
import com.cycleuser.suishen.util.Power
import com.cycleuser.suishen.util.Prefs
import com.cycleuser.suishen.util.Speaker
import com.cycleuser.suishen.util.TranscriptStore
import java.util.Locale
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** One line of the visible conversation. */
sealed class ChatItem {
    data class User(val text: String) : ChatItem()
    data class Agent(val text: String) : ChatItem()
    data class Tool(val name: String, val args: String, val result: String) : ChatItem()
    data class Note(val text: String, val error: Boolean = false) : ChatItem()
}

enum class AgentState { IDLE, LOADING_MODEL, THINKING, ACTING, WAITING_USER, ERROR }

/** A question the agent needs the human to answer before it may continue. */
data class ConfirmRequest(val id: Long, val action: String, val detail: String)

/**
 * The agent loop.
 *
 * One process-wide instance so the model stays warm across UI recreation, and so
 * the floating bubble and the main screen drive the same conversation.
 *
 * Protocol: the model is asked for exactly one JSON object per turn, either a
 * tool call or a final answer. The JSON grammar in the native layer guarantees
 * the shape; this class guarantees the semantics (unknown tools, bad arguments,
 * repeated calls, context overflow) never wedge the loop.
 */
object AgentRuntime {

    private const val TAG = "agent"
    private const val MAX_OBSERVATION_CHARS = 2000

    /** Rows kept on screen and on disk for one conversation. */
    private const val MAX_TRANSCRIPT_ROWS = 240
    private const val MAX_GARBLED_RETRIES = 2
    private const val CONFIRM_TIMEOUT_MS = 60_000L

    /** The easy cases: the protocol's own words, which are never an answer. */
    private val DEGENERATE_ANSWERS = setOf("final", "thought", "true", "false", "null", "none")

    /**
     * Is this "final" an answer, or a placeholder wearing the shape of one?
     *
     * A small model that is told to stop calling tools sometimes fills the field
     * with filler - the protocol's own word ("final"), or "the answer". Listing
     * the words does not work, because there is no end of them. What does work is
     * grounding: a real short answer is nearly always a piece of what the tool
     * just handed back ("80%" is inside "battery: 80%"), so a short answer with
     * nothing in common with the observation is noise. Anything long is left
     * alone; a paraphrase we cannot prove is not our business.
     */
    private fun looksLikePlaceholder(final: String, observation: String): Boolean {
        val answer = final.trim()
        if (answer.isEmpty()) return true
        if (answer.lowercase() in DEGENERATE_ANSWERS) return true
        if (answer.length > 16) return false
        val needle = answer.lowercase().trim('.', '!', '?', '。', '！', '？', ' ', '"', '\'')
        if (needle.isEmpty()) return true
        return !observation.lowercase().contains(needle)
    }

    private lateinit var prefs: Prefs
    private lateinit var appContext: Context

    val engine = LlamaEngine()

    private var registry: ToolRegistry? = null

    private val _items = MutableStateFlow<List<ChatItem>>(emptyList())
    val items: StateFlow<List<ChatItem>> = _items.asStateFlow()

    private val _state = MutableStateFlow(AgentState.IDLE)
    val state: StateFlow<AgentState> = _state.asStateFlow()

    /** Live text of the step being generated right now. */
    private val _streaming = MutableStateFlow("")
    val streaming: StateFlow<String> = _streaming.asStateFlow()

    private val _statusLine = MutableStateFlow("")
    val statusLine: StateFlow<String> = _statusLine.asStateFlow()

    private val _tokPerSecond = MutableStateFlow(0.0)
    val tokPerSecond: StateFlow<Double> = _tokPerSecond.asStateFlow()

    private val _pendingConfirm = MutableStateFlow<ConfirmRequest?>(null)
    val pendingConfirm: StateFlow<ConfirmRequest?> = _pendingConfirm.asStateFlow()

    private var confirmContinuation: CancellableContinuation<Boolean>? = null
    private var confirmCounter = 0L

    /** Set by [cancel]: the turn in flight ends itself at the next safe point. */
    @Volatile
    private var stopWasRequested = false

    /** Model-facing conversation. */
    private val history = mutableListOf<ChatMessage>()
    private var systemPrompt: String = ""

    /** Tool names this conversation has needed so far; empty means "all of them". */
    private var conversationTools: Set<String> = emptySet()

    val busy: Boolean
        get() = _state.value == AgentState.THINKING || _state.value == AgentState.ACTING ||
            _state.value == AgentState.WAITING_USER || _state.value == AgentState.LOADING_MODEL

    fun init(context: Context, prefs: Prefs) {
        this.appContext = context.applicationContext
        this.prefs = prefs
        MemoryStore.init(this.appContext)
        if (registry == null) registry = ToolRegistry(prefs)
        // Last time the app was closed, the conversation was left behind: swipe it
        // away and every answer that took ten seconds to generate was gone, which
        // is what made the whole app feel like a demo. It comes back from the flash
        // here, read off the main thread - a slow launch is worse than the rows
        // filling in a frame later, and a first message sent before they land wins.
        TranscriptStore.loadAsync(this.appContext) { saved ->
            if (_items.value.isNotEmpty()) return@loadAsync  // a turn already began
            _items.value = saved.items
            if (history.isEmpty() && saved.history.isNotEmpty()) {
                history += saved.history
                conversationTools = saved.tools
            }
        }
    }

    fun refreshTools() {
        registry = ToolRegistry(prefs)
    }

    // -----------------------------------------------------------------------
    // Model lifecycle
    // -----------------------------------------------------------------------

    suspend fun ensureLoaded(): Result<Unit> {
        val selected = prefs.modelPath
        if (engine.isLoaded && (selected == null || selected == engine.modelPath)) {
            return Result.success(Unit)
        }
        val path = selected ?: return Result.failure(IllegalStateException("no model selected"))
        // A different model was picked since the last turn. Waiting for the engine
        // here is what makes the swap safe: nothing is generating now, the KV cache
        // belongs to the old model anyway, and the answer about to be written
        // should come from the model the user just chose.
        if (engine.isLoaded) engine.unloadNow()
        _state.value = AgentState.LOADING_MODEL
        _statusLine.value = appContext.getString(R.string.chat_status_loading)
        return try {
            val started = System.currentTimeMillis()
            engine.load(path, prefs.nCtx, prefs.nThreads, prefs.nBatch)
            val seconds = (System.currentTimeMillis() - started) / 1000.0
            // The chat line already carries the model's name, so the status line
            // says only what happened: loading a two-gigabyte model on a phone is
            // slow enough that people want to know it finished and how long it took.
            AppLog.i(TAG, "model ready: ${engine.facts.desc.ifEmpty { path }} " +
                "(%.1f s)".format(Locale.US, seconds))
            _state.value = AgentState.IDLE
            _statusLine.value = appContext.getString(R.string.chat_status_ready, seconds)
            Result.success(Unit)
        } catch (c: kotlinx.coroutines.CancellationException) {
            // A cancelled load is not a failed one; the caller's own cancellation
            // says that better than an error note in the transcript.
            _state.value = AgentState.IDLE
            throw c
        } catch (t: Throwable) {
            AppLog.e(TAG, "model load failed", t)
            _state.value = AgentState.ERROR
            Result.failure(t)
        }
    }

    /**
     * Give the model's memory back and keep the conversation.
     *
     * This used to reset the conversation along with it, so picking another model -
     * or pressing Save after editing the context size, which unloads - wiped the
     * transcript off the screen. The gigabytes belong to the model; the questions
     * and answers do not. The text stays where it is and the next turn replays it
     * into whatever model is loaded by then.
     */
    fun unload() {
        val freed = engine.unload()
        if (!freed) {
            // Something is generating. The engine cannot be freed under it, so the
            // swap waits for the next turn, which reloads from prefs anyway.
            AppLog.i(TAG, "model swap deferred to the next turn")
        }
        _state.value = AgentState.IDLE
        _statusLine.value = appContext.getString(
            if (freed) R.string.chat_status_unloaded else R.string.chat_status_swap_pending,
        )
    }

    fun resetConversation() {
        history.clear()
        systemPrompt = ""
        conversationTools = emptySet()
        engine.resetContext()
        _items.value = emptyList()
        _streaming.value = ""
        TranscriptStore.clear(appContext)
    }

    fun cancel() {
        engine.cancel()
        stopWasRequested = true
        confirmContinuation?.let {
            if (it.isActive) it.resume(false)
        }
        confirmContinuation = null
        _pendingConfirm.value = null
        // The turn normally puts the interface back to idle when it finishes. But
        // cancel() is also how a turn is stopped when its coroutine is already
        // gone - a tab flip during a risky-action confirmation does exactly that -
        // and without this the state would stay THINKING or WAITING_USER: send
        // greyed out, Stop doing nothing, and killing the app the only way out.
        if (_state.value != AgentState.IDLE) {
            _state.value = AgentState.IDLE
            _streaming.value = ""
        }
    }

    // -----------------------------------------------------------------------
    // Confirmation round trip
    // -----------------------------------------------------------------------

    private val confirmer = Confirmer { action, detail ->
        if (!prefs.confirmRisky) {
            true
        } else {
            _pendingConfirm.value = ConfirmRequest(++confirmCounter, action, detail)
            _state.value = AgentState.WAITING_USER
            val answer = withTimeoutOrNull(CONFIRM_TIMEOUT_MS) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    confirmContinuation = cont
                }
            }
            confirmContinuation = null
            _pendingConfirm.value = null
            _state.value = AgentState.ACTING
            answer ?: false
        }
    }

    fun answerConfirm(approved: Boolean) {
        val cont = confirmContinuation
        confirmContinuation = null
        _pendingConfirm.value = null
        if (cont != null && cont.isActive) cont.resume(approved)
    }

    // -----------------------------------------------------------------------
    // The loop
    // -----------------------------------------------------------------------

    suspend fun send(userText: String, speak: Boolean = false) {
        // A generation can run for minutes and it can run with the screen off.
        // Holding a partial wake lock for its duration is what stops the cpu
        // from idling between tokens and stretching the answer out.
        Power.withAwakeCpu(appContext, "cycleuser:generate") {
            sendLocked(userText, speak)
        }
    }

    private suspend fun sendLocked(userText: String, speak: Boolean = false) {
        if (busy) {
            AppLog.w(TAG, "send ignored: already busy")
            return
        }
        val tools = registry ?: return
        stopWasRequested = false
        append(ChatItem.User(userText))

        // Obvious one-word commands skip the model entirely. A 0.8B model asked to
        // "关闭声音" spent 35 s of prefill, reasoned that it should call the silence
        // tool, and then answered with the user's own words; this path has no
        // interpretation step to get wrong, and it works with no model loaded.
        val local = LocalIntents.parse(userText) ?: FastCommands.match(userText)
            ?.let { LocalIntents.Action(it.tool, it.args, it.replyRes, it.replyText) }
        val fast = local
        if (fast != null) {
            val spec = tools.find(fast.tool)
            if (spec != null) {
                _state.value = AgentState.ACTING
                val args = Args(org.json.JSONObject(fast.args as Map<*, *>))
                val result = try {
                    runTool(spec, args)
                } catch (c: kotlinx.coroutines.CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    AppLog.e(TAG, "fast command ${spec.name} threw", t)
                    "error: ${spec.name} failed (${t.javaClass.simpleName}: ${t.message})"
                }
                AppLog.i(TAG, "fast command: ${spec.name} -> $result")
                append(ChatItem.Tool(spec.name, args.json.toString(), result))
                val ok = !result.startsWith("error:")
                append(ChatItem.Agent(if (ok) replyTextFor(fast) else result))
                _state.value = AgentState.IDLE
                return
            }
        }

        ensureLoaded().onFailure { failure ->
            _state.value = AgentState.ERROR
            append(
                ChatItem.Note(
                    appContext.getString(R.string.chat_note_model_load_failed, failure.message ?: ""),
                    error = true,
                ),
            )
            return
        }

        // Rebuilt every turn so the tool section can shrink to what this request
        // needs. The header above it is byte-identical, so the engine's prefix
        // cache still matches and only the tail is re-prefilled.
        systemPrompt = buildSystemPrompt(tools, userText)
        AppLog.i(TAG, "system prompt: ${systemPrompt.length} chars, ctx ${prefs.nCtx}")
        if (history.isEmpty()) {
            history += ChatMessage("system", systemPrompt)
        } else {
            history[0] = ChatMessage("system", systemPrompt)
        }
        history += ChatMessage("user", withFreshContext(userText))

        var step = 0
        var garbled = 0
        // A small model can get stuck calling the same tool with the same arguments
        // forever (measured: time_now eight times in a row, each one a wasted second
        // and a growing history). The second identical call earns a hard nudge, the
        // third ends the turn with whatever the tool already said.
        var lastCall: String? = null
        var lastUnknown: String? = null
        var handedOver = false
        var repeated = 0
        var lastObservation: String? = null
        val maxSteps = prefs.maxSteps.coerceIn(1, 24)

        while (step < maxSteps) {
            step++
            _state.value = AgentState.THINKING
            _streaming.value = ""

            val generation = try {
                runGeneration()
            } catch (e: ContextOverflowException) {
                AppLog.w(TAG, "context overflow, compacting history")
                val before = history.size
                compactHistory(aggressive = true)
                if (history.size == before) {
                    append(
                        ChatItem.Note(
                            appContext.getString(R.string.chat_note_context_full), error = true,
                        ),
                    )
                    break
                }
                history += ChatMessage("user", "(the earlier part of this conversation was trimmed to fit)")
                step--  // the failed step does not count
                continue
            } catch (c: kotlinx.coroutines.CancellationException) {
                // A cancelled turn is not a failed one. Swallowing this made
                // leaving the tab mid-answer look like the model had broken: the
                // transcript got a "Generation failed:" note with nothing after
                // the colon, because cancelling a coroutine has no message.
                AppLog.i(TAG, "turn cancelled")
                throw c
            } catch (t: Throwable) {
                AppLog.e(TAG, "generation failed", t)
                _state.value = AgentState.ERROR
                append(
                    ChatItem.Note(
                        appContext.getString(R.string.chat_note_generation_failed, t.message ?: ""),
                        error = true,
                    ),
                )
                break
            }

            _streaming.value = ""
            _tokPerSecond.value = generation.tokensPerSecond
            _statusLine.value = "%.1f tok/s".format(generation.tokensPerSecond)

            if (stopWasRequested) {
                // Stop means stop. The half-written text is not a step: parsed
                // anyway it could fire a tool call nobody asked for, and when the
                // model had barely started it produced an error note claiming the
                // model "produced nothing" when the truth is that you stopped it.
                stopWasRequested = false
                append(ChatItem.Note(appContext.getString(R.string.chat_note_stopped)))
                break
            }

            val raw = generation.text
            if (raw.isBlank()) {
                _state.value = AgentState.ERROR
                append(
                    ChatItem.Note(
                        appContext.getString(R.string.chat_note_empty), error = true,
                    ),
                )
                break
            }

            history += ChatMessage("assistant", raw)

            val parsed = AgentStep.parse(raw)
            if (parsed == null) {
                garbled++
                if (garbled > MAX_GARBLED_RETRIES) {
                    append(
                    ChatItem.Note(
                        appContext.getString(R.string.chat_note_unusable_step, raw.take(300)),
                        error = true,
                    ),
                )
                    break
                }
                history += ChatMessage(
                    "user",
                    "Observation: that reply was not valid. Answer with one JSON object only: " +
                        "{\"thought\":\"...\",\"tool\":\"...\",\"args\":{...}} or {\"thought\":\"...\",\"final\":\"...\"}",
                )
                continue
            }
            garbled = 0

            if (parsed.thought.isNotBlank()) {
                AppLog.i(TAG, "thought: ${parsed.thought.take(160)}")
            }

            if (parsed.isFinal) {
                var answer = parsed.final.orEmpty().trim()
                val observation = lastObservation
                if (observation != null && !observation.startsWith("error:") &&
                    looksLikePlaceholder(answer, observation)
                ) {
                    // The model filled "final" with noise while a real tool result
                    // sits a row above, so show what is actually known.
                    AppLog.w(TAG, "placeholder final answer \"$answer\", using the tool result")
                    append(
                        ChatItem.Note(
                            if (answer.isEmpty()) {
                                appContext.getString(R.string.chat_note_no_answer_used_tool)
                            } else {
                                appContext.getString(
                                    R.string.chat_note_placeholder_answer, answer,
                                )
                            },
                        )
                    )
                    answer = observation
                    handedOver = true
                }
                append(ChatItem.Agent(answer.ifEmpty { "(no answer)" }))
                if (speak || prefs.speakReplies) Speaker.speak(appContext, answer)
                compactHistory(aggressive = false)
                _state.value = AgentState.IDLE
                _statusLine.value = appContext.getString(R.string.chat_status_steps, step)
                return
            }

            val toolName = parsed.tool!!
            val spec = tools.find(toolName)
            if (spec == null) {
                if (toolName == lastUnknown) {
                    // It was given the list of tools and asked for the same impossible
                    // one again. A small model does this until the step budget runs
                    // out, so the transcript says what happened instead of a row of
                    // identical warnings.
                    AppLog.w(TAG, "giving up on unknown tool \"$toolName\"")
                    append(
                        ChatItem.Note(
                            appContext.getString(
                                R.string.chat_note_unknown_tool_stopped, toolName,
                            ),
                            error = true,
                        )
                    )
                    break
                }
                lastUnknown = toolName
                val names = tools.tools.joinToString(", ") { it.name }
                history += ChatMessage(
                    "user",
                    "Observation: there is no tool called \"$toolName\". Available tools: $names",
                )
                append(
                    ChatItem.Note(
                        appContext.getString(R.string.chat_note_unknown_tool, toolName),
                        error = true,
                    ),
                )
                continue
            }

            _state.value = AgentState.ACTING
            val argsText = parsed.args.json.toString()
            val thisCall = "${spec.name}|$argsText"
            if (thisCall == lastCall) {
                repeated++
                if (repeated >= 2) {
                    AppLog.w(TAG, "giving up on a repeated ${spec.name} call")
                    // Better than a dead end: the tool already produced an answer,
                    // so show it and say where it came from.
                    val last = lastObservation
                    if (!last.isNullOrBlank() && !last.startsWith("error:")) {
                        append(
                            ChatItem.Note(
                                appContext.getString(R.string.chat_note_repeat_used, spec.name),
                            ),
                        )
                        append(ChatItem.Agent(last))
                        handedOver = true
                    } else {
                        append(
                            ChatItem.Note(
                                appContext.getString(
                                    R.string.chat_note_repeat_stopped, spec.name,
                                ),
                                error = true,
                            )
                        )
                    }
                    break
                }
                append(
                    ChatItem.Note(
                        appContext.getString(R.string.chat_note_nudge, spec.name),
                    ),
                )
                history += ChatMessage(
                    "user",
                    "You already called ${spec.name} and have its result above. " +
                        "Do not call it again. Reply now with a \"final\" answer.",
                )
                continue
            }
            lastCall = thisCall
            repeated = 0
            AppLog.i(TAG, "tool ${spec.name} $argsText")

            val allowed = !spec.risky || confirmer.confirm(spec.name, argsText)
            val result = if (!allowed) {
                "error: the user declined this action"
            } else {
                try {
                    runTool(spec, parsed.args)
                } catch (c: kotlinx.coroutines.CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    AppLog.e(TAG, "tool ${spec.name} threw", t)
                    "error: ${spec.name} failed (${t.javaClass.simpleName}: ${t.message})"
                }
            }

            val trimmedResult = result.take(MAX_OBSERVATION_CHARS)
            lastObservation = trimmedResult
            append(ChatItem.Tool(spec.name, argsText, trimmedResult))
            history += ChatMessage("user", "Observation from ${spec.name}: $trimmedResult")
            compactHistory(aggressive = false)
        }

        // Every break out of the loop above already said why in the transcript. What
        // they all still have to do is put the interface back to idle: a turn that
        // stops early without this leaves "Thinking…" on screen, the send button
        // dead, and the app looking frozen while nothing at all is running.
        if (_state.value != AgentState.IDLE) {
            if (step >= maxSteps) {
                append(
                    ChatItem.Note(
                        appContext.getString(R.string.chat_note_step_limit, maxSteps),
                    )
                )
            }
            _state.value = AgentState.IDLE
            // Handing the tool's own result over as the answer is a finished turn,
            // not a failure; "stopped" there reads like nothing was answered.
            _statusLine.value = if (handedOver) {
                appContext.getString(R.string.chat_status_steps, step)
            } else {
                appContext.getString(R.string.chat_status_stopped)
            }
        }
    }

    private suspend fun runGeneration(): com.cycleuser.suishen.llm.Generation {
        val building = StringBuilder()
        var stopRequested = false
        val params = SamplingParams(
            maxTokens = prefs.maxTokensPerStep.coerceIn(48, 2048),
            temperature = prefs.temperature,
            topK = prefs.topK,
            minP = prefs.minP,
            topP = prefs.topP,
            repeatPenalty = prefs.repeatPenalty,
            useGrammar = prefs.useGrammar,
        )

        val generation = engine.chat(history.toList(), params) { piece ->
            building.append(piece)
            _streaming.value = building.toString()
            // Stop the moment a complete JSON object exists: the grammar permits
            // trailing chatter and every extra token on a phone costs real time.
            if (!stopRequested && JsonScanner.firstCompleteObject(building.toString()) != null) {
                stopRequested = true
                engine.cancel()
            }
        }

        // A generation stopped by our own early exit reports cancelled = true;
        // that is expected here and must not be shown as a user cancellation.
        if (generation.text.isBlank() && building.isNotEmpty()) {
            return generation.copy(text = building.toString())
        }
        return generation
    }

    // -----------------------------------------------------------------------
    // Prompt construction
    // -----------------------------------------------------------------------

    internal fun buildSystemPrompt(tools: ToolRegistry, query: String? = null): String {
        val sb = StringBuilder()
        sb.append(
            """
            You are SuiShen, an on-device Android assistant. You do things on this phone yourself.

            Reply with exactly one JSON object, nothing else:
              {"thought":"why I am doing this","tool":"tool_name","args":{...}}   to act
              {"thought":"why","final":"the answer"}                            to answer

            Rules:
            1. ui_dump before touching the screen; indices are from the newest dump only.
            2. Use only the tools listed below, with their argument names.
            3. A tool result arrives as "Observation from <tool>". If it starts with "error:",
               try another way or explain it in "final".
            4. Never claim something you did not do.
            5. "final" is in the user's language, short.
            6. If the request is only a question, answer it; if it asks for a change, call the
               tool that changes it. Never reply with instructions for doing it by hand.
            7. Do not repeat a call that already failed the same way.

            Shape examples (not content):
              关闭声音 -> {"thought":"mute","tool":"silence","args":{}}
              十分钟倒计时 -> {"thought":"timer","tool":"set_timer","args":{"minutes":10}}
            """.trimIndent()
        )
        // The shortlist is per conversation, not per turn: changing it changes the
        // prompt, which throws away the engine's prefix cache and pays a full
        // prefill again. New tools are merged in only when a later request needs
        // them, so a chat about one thing keeps one small prompt.
        val matched = query?.let { tools.shortlistFor(it) }.orEmpty()
        val merged = conversationTools + matched.map { it.name }
        conversationTools = merged
        val shortlist = if (merged.isEmpty() || merged.size >= tools.tools.size) {
            null
        } else {
            tools.tools.filter { it.name in merged }
        }
        if (shortlist == null) {
            sb.append("\n\nTools:\n")
            sb.append(tools.promptSection())
        } else {
            sb.append("\n\nTools that fit this request (use only these):\n")
            sb.append(tools.promptSection(shortlist))
        }

        val memory = MemoryStore.asPromptBlock()
        if (memory.isNotEmpty()) {
            sb.append("\nThings you remember:\n").append(memory).append('\n')
        }

        val extra = prefs.systemPromptExtra.trim()
        if (extra.isNotEmpty()) {
            sb.append("\nExtra instructions from the user:\n").append(extra).append('\n')
        }

        sb.append("\nThis device: ").append(DeviceController.screenSize().let { "${it.first}x${it.second}" })
        sb.append(", Android ").append(android.os.Build.VERSION.RELEASE)
        sb.append(", ").append(android.os.Build.MANUFACTURER).append(' ').append(android.os.Build.MODEL)
        if (!DeviceController.available) {
            sb.append("\nWARNING: the accessibility service is OFF, so screen tools will fail. Tell the user to enable it.")
        }
        return sb.toString()
    }

    /** Turns the local command's reply resource into text in the app's language. */
    private fun replyTextFor(action: LocalIntents.Action): String = runCatching {
        when (action.replyRes) {
            R.string.say_volume ->
                appContext.getString(action.replyRes, action.replyText, action.replyNumber)
            R.string.say_brightness -> appContext.getString(action.replyRes, action.replyNumber)
            R.string.say_alarm, R.string.say_timer, R.string.say_settings ->
                appContext.getString(action.replyRes, action.replyText)
            else -> appContext.getString(action.replyRes)
        }
    }.getOrDefault("${action.tool}: done")

    /** Fresh facts go in the user turn so the system prompt stays cacheable. */
    internal fun withFreshContext(userText: String): String {
        val battery = runCatching { batteryPercent() }.getOrDefault(-1)
        return buildString {
            append("Context: ").append(SystemController.now())
            append(", screen: ").append(DeviceController.foregroundPackage.ifEmpty { "unknown" })
            if (battery in 0..100) append(", battery ").append(battery).append('%')
            append("\nRequest: ").append(userText)
        }
    }

    private fun batteryPercent(): Int {
        val bm = appContext.getSystemService(Context.BATTERY_SERVICE) as? android.os.BatteryManager
        return bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
    }

    // -----------------------------------------------------------------------
    // History management
    // -----------------------------------------------------------------------

    private fun compactHistory(aggressive: Boolean) {
        val budget = (prefs.nCtx * 3).coerceAtLeast(2000)  // ~3 chars per token
        val target = if (aggressive) budget / 2 else budget

        // history[0] is the system prompt and history[1] the original request:
        // both stay, everything in between is expendable.
        while (history.size > 4 && renderedLength() > target) {
            history.removeAt(2)
        }
    }

    private fun renderedLength(): Int = history.sumOf { it.content.length + 16 }

    private fun append(item: ChatItem) {
        val all = _items.value + item
        // The transcript is kept for the whole process now, so it needs a ceiling:
        // a long session of screen reads carries rows of two thousand characters
        // each, and rebuilding a list of thousands of them for every new row turns
        // appending into the slowest thing on the screen. Old rows fall off the
        // top, which is what the model has been doing with its own history all
        // along.
        _items.value = if (all.size > MAX_TRANSCRIPT_ROWS) all.takeLast(MAX_TRANSCRIPT_ROWS) else all
        TranscriptStore.scheduleSave(
            appContext, _items.value, history, systemPrompt, conversationTools,
        )
    }

    /**
     * Run one tool away from the main thread.
     *
     * A turn is started from a fragment, so left alone every tool would run on the
     * UI thread: `library_find` reads a multi-megabyte book and lowercases it, the
     * screen tools walk the accessibility tree, a picture read waits on a camera
     * app. Those take seconds, and seconds on the main thread are an "app is not
     * responding" dialog rather than a slow answer. What a tool truly needs on the
     * main thread - the accessibility node calls - hops there itself.
     */
    private suspend fun runTool(spec: ToolSpec, args: Args): String =
        withContext(Dispatchers.IO) { spec.execute(args) }

    fun clearTranscript() {
        _items.value = emptyList()
        _streaming.value = ""
    }

    /** Used by the self-test to inspect what the model was actually asked. */
    fun debugHistory(): List<ChatMessage> = history.toList()
}
