package com.cycleuser.suishen.agent

import android.content.Context
import com.cycleuser.suishen.control.DeviceController
import com.cycleuser.suishen.control.SystemController
import com.cycleuser.suishen.llm.ChatMessage
import com.cycleuser.suishen.llm.ContextOverflowException
import com.cycleuser.suishen.llm.LlamaEngine
import com.cycleuser.suishen.llm.SamplingParams
import com.cycleuser.suishen.util.AppLog
import com.cycleuser.suishen.util.MemoryStore
import com.cycleuser.suishen.util.Power
import com.cycleuser.suishen.util.Prefs
import com.cycleuser.suishen.util.Speaker
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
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
    private const val MAX_GARBLED_RETRIES = 2
    private const val CONFIRM_TIMEOUT_MS = 60_000L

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

    /** Model-facing conversation. */
    private val history = mutableListOf<ChatMessage>()
    private var systemPrompt: String = ""

    val busy: Boolean
        get() = _state.value == AgentState.THINKING || _state.value == AgentState.ACTING ||
            _state.value == AgentState.WAITING_USER || _state.value == AgentState.LOADING_MODEL

    fun init(context: Context, prefs: Prefs) {
        this.appContext = context.applicationContext
        this.prefs = prefs
        MemoryStore.init(this.appContext)
        if (registry == null) registry = ToolRegistry(prefs)
    }

    fun refreshTools() {
        registry = ToolRegistry(prefs)
    }

    // -----------------------------------------------------------------------
    // Model lifecycle
    // -----------------------------------------------------------------------

    suspend fun ensureLoaded(): Result<Unit> {
        if (engine.isLoaded) return Result.success(Unit)
        val path = prefs.modelPath
            ?: return Result.failure(IllegalStateException("no model selected"))
        _state.value = AgentState.LOADING_MODEL
        _statusLine.value = "loading model"
        return try {
            engine.load(path, prefs.nCtx, prefs.nThreads, prefs.nBatch)
            _state.value = AgentState.IDLE
            _statusLine.value = "${engine.facts.desc.ifEmpty { path.substringAfterLast('/') }} ready"
            Result.success(Unit)
        } catch (t: Throwable) {
            AppLog.e(TAG, "model load failed", t)
            _state.value = AgentState.ERROR
            Result.failure(t)
        }
    }

    fun unload() {
        engine.unload()
        _state.value = AgentState.IDLE
        _statusLine.value = "model unloaded"
        resetConversation()
    }

    fun resetConversation() {
        history.clear()
        systemPrompt = ""
        engine.resetContext()
        _items.value = emptyList()
        _streaming.value = ""
    }

    fun cancel() {
        engine.cancel()
        confirmContinuation?.let {
            if (it.isActive) it.resume(false)
        }
        confirmContinuation = null
        _pendingConfirm.value = null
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

    suspend fun send(userText: String) {
        // A generation can run for minutes and it can run with the screen off.
        // Holding a partial wake lock for its duration is what stops the cpu
        // from idling between tokens and stretching the answer out.
        Power.withAwakeCpu(appContext, "cycleuser:generate") {
            sendLocked(userText)
        }
    }

    private suspend fun sendLocked(userText: String) {
        if (busy) {
            AppLog.w(TAG, "send ignored: already busy")
            return
        }
        val tools = registry ?: return
        append(ChatItem.User(userText))

        // Obvious one-word commands skip the model entirely. A 0.8B model asked to
        // "关闭声音" spent 35 s of prefill, reasoned that it should call the silence
        // tool, and then answered with the user's own words; this path has no
        // interpretation step to get wrong, and it works with no model loaded.
        val local = LocalIntents.parse(userText) ?: FastCommands.match(userText)
            ?.let { LocalIntents.Action(it.tool, it.args, it.reply) }
        val fast = local
        if (fast != null) {
            val spec = tools.find(fast.tool)
            if (spec != null) {
                _state.value = AgentState.ACTING
                val args = Args(org.json.JSONObject(fast.args as Map<*, *>))
                val result = try {
                    spec.execute(args)
                } catch (t: Throwable) {
                    AppLog.e(TAG, "fast command ${spec.name} threw", t)
                    "error: ${spec.name} failed (${t.javaClass.simpleName}: ${t.message})"
                }
                AppLog.i(TAG, "fast command: ${spec.name} -> $result")
                append(ChatItem.Tool(spec.name, args.json.toString(), result))
                val ok = !result.startsWith("error:")
                append(ChatItem.Agent(if (ok) fast.reply else result))
                _state.value = AgentState.IDLE
                return
            }
        }

        ensureLoaded().onFailure { failure ->
            _state.value = AgentState.ERROR
            append(ChatItem.Note("Could not load the model: ${failure.message}", error = true))
            return
        }

        if (history.isEmpty()) {
            systemPrompt = buildSystemPrompt(tools)
            history += ChatMessage("system", systemPrompt)
        }
        history += ChatMessage("user", withFreshContext(userText))

        var step = 0
        var garbled = 0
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
                    append(ChatItem.Note("The conversation no longer fits in the context window. Start a new chat or raise the context size in Settings.", error = true))
                    break
                }
                history += ChatMessage("user", "(the earlier part of this conversation was trimmed to fit)")
                step--  // the failed step does not count
                continue
            } catch (t: Throwable) {
                AppLog.e(TAG, "generation failed", t)
                _state.value = AgentState.ERROR
                append(ChatItem.Note("Generation failed: ${t.message}", error = true))
                break
            }

            _streaming.value = ""
            _tokPerSecond.value = generation.tokensPerSecond
            _statusLine.value = "%.1f tok/s".format(generation.tokensPerSecond)

            val raw = generation.text
            if (raw.isBlank()) {
                _state.value = AgentState.ERROR
                append(ChatItem.Note("The model produced nothing (cancelled?).", error = true))
                break
            }

            history += ChatMessage("assistant", raw)

            val parsed = AgentStep.parse(raw)
            if (parsed == null) {
                garbled++
                if (garbled > MAX_GARBLED_RETRIES) {
                    append(ChatItem.Note("The model did not produce a usable step. Raw output: ${raw.take(300)}", error = true))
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
                val answer = parsed.final.orEmpty().trim()
                append(ChatItem.Agent(answer.ifEmpty { "(no answer)" }))
                if (prefs.speakReplies) Speaker.speak(answer)
                compactHistory(aggressive = false)
                _state.value = AgentState.IDLE
                _statusLine.value = "done in $step step(s)"
                return
            }

            val toolName = parsed.tool!!
            val spec = tools.find(toolName)
            if (spec == null) {
                val names = tools.tools.joinToString(", ") { it.name }
                history += ChatMessage(
                    "user",
                    "Observation: there is no tool called \"$toolName\". Available tools: $names",
                )
                append(ChatItem.Note("model asked for an unknown tool \"$toolName\"", error = true))
                continue
            }

            _state.value = AgentState.ACTING
            val argsText = parsed.args.json.toString()
            AppLog.i(TAG, "tool ${spec.name} $argsText")

            val allowed = !spec.risky || confirmer.confirm(spec.name, argsText)
            val result = if (!allowed) {
                "error: the user declined this action"
            } else {
                try {
                    spec.execute(parsed.args)
                } catch (t: Throwable) {
                    AppLog.e(TAG, "tool ${spec.name} threw", t)
                    "error: ${spec.name} failed (${t.javaClass.simpleName}: ${t.message})"
                }
            }

            val trimmedResult = result.take(MAX_OBSERVATION_CHARS)
            append(ChatItem.Tool(spec.name, argsText, trimmedResult))
            history += ChatMessage("user", "Observation from ${spec.name}: $trimmedResult")
            compactHistory(aggressive = false)
        }

        if (step >= maxSteps && _state.value != AgentState.IDLE) {
            append(
                ChatItem.Note(
                    "Stopped after $maxSteps steps without a final answer. Raise the step limit in Settings or rephrase the request.",
                )
            )
            _state.value = AgentState.IDLE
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

    internal fun buildSystemPrompt(tools: ToolRegistry): String {
        val sb = StringBuilder()
        sb.append(
            """
            You are SuiShen, an assistant that runs entirely on this Android phone and controls it for the user.
            You are the only one who can touch the phone, so when the user asks for something that needs the screen, you do it yourself.

            You reply with exactly ONE JSON object and nothing else:
              {"thought": "<short private reasoning>", "tool": "<tool name>", "args": {<arguments>}}
            to use a tool, or
              {"thought": "<short private reasoning>", "final": "<answer for the user>"}
            to answer the user and finish the task.

            Rules:
            1. One JSON object per reply. No markdown, no code fences, no text outside the JSON.
            2. Call ui_dump before touching the screen, and again after every action: indices refer to the newest dump only.
            3. Use only the tools below and only the argument names given. Do not invent arguments.
            4. Every tool result comes back as an "Observation from <tool>" message. If it starts with "error:", either try a different approach or explain the problem in a "final" answer.
            5. Never claim you did something you did not do.
            6. Write "final" in the same language the user wrote in, and keep it short.
            7. If the request is ambiguous, ask one short question using "final".
            8. Do not repeat a tool call that already failed in the same way.
            9. When the user asks you to change something on the phone (sound, volume, brightness,
               torch, ringer, alarm, timer, app), call the tool that does it. Never answer with
               instructions for doing it by hand, and never say you cannot when a tool exists.
            10. The direct tools: silence (关闭声音, 静音, mute), unsilence (打开声音, 取消静音),
               set_volume, set_ringer, set_brightness, set_torch.

            Examples of the shape, not of the content:
              用户说 关闭声音 -> {"thought":"静音","tool":"silence","args":{}}
              用户说 设一个明天七点的闹钟 -> {"thought":"闹钟","tool":"set_alarm","args":{"hour":7,"minute":0}}
              用户说 十分钟倒计时 -> {"thought":"计时器","tool":"set_timer","args":{"minutes":10}}
              用户说 打开蓝牙设置 -> {"thought":"设置页","tool":"open_settings","args":{"panel":"bluetooth"}}
            """.trimIndent()
        )
        sb.append("\n\nTools:\n")
        sb.append(tools.promptSection())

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
        _items.value = _items.value + item
    }

    fun clearTranscript() {
        _items.value = emptyList()
        _streaming.value = ""
    }

    /** Used by the self-test to inspect what the model was actually asked. */
    fun debugHistory(): List<ChatMessage> = history.toList()
}
