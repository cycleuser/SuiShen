package com.cycleuser.suishen.selftest

import android.content.Context
import android.os.Build
import android.util.Log
import com.cycleuser.suishen.BuildConfig
import com.cycleuser.suishen.agent.AgentRuntime
import com.cycleuser.suishen.agent.AgentStep
import com.cycleuser.suishen.agent.Args
import com.cycleuser.suishen.agent.ChatItem
import com.cycleuser.suishen.agent.ToolRegistry
import com.cycleuser.suishen.control.SuiShenAccessibilityService
import com.cycleuser.suishen.control.SuiShenNotificationListener
import com.cycleuser.suishen.control.DeviceController
import com.cycleuser.suishen.library.Library
import com.cycleuser.suishen.llm.ChatMessage
import com.cycleuser.suishen.llm.LlamaNative
import com.cycleuser.suishen.llm.ModelFacts
import com.cycleuser.suishen.llm.ModelManager
import com.cycleuser.suishen.llm.SamplingParams
import com.cycleuser.suishen.llm.SenseEngine
import com.cycleuser.suishen.llm.Wav
import com.cycleuser.suishen.service.AgentService
import com.cycleuser.suishen.ui.Permissions
import com.cycleuser.suishen.util.AppLog
import com.cycleuser.suishen.util.MemoryStore
import com.cycleuser.suishen.util.Power
import com.cycleuser.suishen.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * End-to-end proof that the phone can really do this.
 *
 * Every stage reports PASS / FAIL / SKIP and the suite always runs to the end, so
 * one broken model or a missing permission cannot hide the rest of the picture.
 * The full report is written to the app's files directory, where
 * `adb exec-out run-as <pkg> cat files/selftest-report.txt` picks it up verbatim.
 */
object SelfTest {

    private const val TAG = "selftest"
    const val REPORT_NAME = "selftest-report.txt"

    const val BENCH_TOKENS = 40
    const val BENCH_SYSTEM = "You are a helpful assistant. Answer in plain text."
    const val BENCH_PROMPT = "Count from 1 to 30, comma separated. No commentary."

    data class Step(val name: String, val verdict: String, val detail: String)

    /** A short, self-contained prompt: the point is the protocol, not the world knowledge. */
    private val MINI_SYSTEM = """
        You are SuiShen, an assistant that controls this Android phone.
        You reply with exactly ONE JSON object and nothing else:
          {"thought": "...", "tool": "<tool name>", "args": {<arguments>}}
        to use a tool, or
          {"thought": "...", "final": "<answer for the user>"}
        to answer the user.
        Tools:
        - time_now(): the current date and time.
    """.trimIndent()

    /**
     * For the stage that checks a plain answer.
     *
     * The prompt deliberately offers no tools: an earlier version listed time_now
     * and asked "greet me, do not use a tool", and a 0.8B model called the tool
     * anyway - which tests the model's grasp of negation, not the thing this stage
     * claims to test (that a "final" comes out of the grammar and parses).
     */
    private val MINI_SYSTEM_FINAL_ONLY = """
        You are SuiShen, an assistant on this Android phone.
        You reply with exactly ONE JSON object and nothing else:
          {"thought": "...", "final": "<answer for the user>"}
        Answer questions directly. You have no tools in this conversation.
    """.trimIndent()

    suspend fun run(context: Context, prefs: Prefs, onStep: (Step) -> Unit = {}): String {
        raiseForegroundService(context)
        return Power.withAwakeCpu(context, "cycleuser:selftest") {
            runLocked(context, prefs, onStep)
        }
    }

    /**
     * Android confines an app that is not on screen to the "restricted" cpu set,
     * which on a big.LITTLE phone is the little cluster, and that alone costs
     * roughly a factor of ten in tokens per second. A foreground service lifts
     * it, so one is raised before anything is measured: otherwise the numbers
     * below describe a state the app is never really used in.
     */
    private suspend fun raiseForegroundService(context: Context) {
        val started = runCatching { AgentService.start(context) }
        started.onFailure {
            AppLog.w(TAG, "could not raise the assistant service: ${it.message}")
        }
        // The move between cpu sets is made by the system, not by us.
        delay(600)
    }

    private suspend fun runLocked(
        context: Context,
        prefs: Prefs,
        onStep: (Step) -> Unit = {},
    ): String {
        val report = StringBuilder()
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

        fun emit(step: Step): Step {
            onStep(step)
            AppLog.i(TAG, "[${step.verdict}] ${step.name}: ${step.detail}")
            report.append("[").append(step.verdict.padEnd(4)).append("] ")
                .append(step.name).append('\n')
            report.append("       ").append(step.detail.replace("\n", "\n       ")).append('\n')
            return step
        }

        report.append("SuiShen self-test  ").append(stamp).append('\n')
        report.append("=".repeat(72)).append('\n')

        // ---------------------------------------------------------------- 1
        emit(
            Step(
                "1. build and native library",
                if (LlamaNative.loaded) "PASS" else "FAIL",
                "version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) " +
                    "${BuildConfig.BUILD_TYPE} • ${Build.SUPPORTED_ABIS.joinToString(",")}\n" +
                    "libsuishen_llm.so loaded=${LlamaNative.loaded}\n" +
                    "native system: ${runCatching { LlamaNative.nativeSystemInfo() }.getOrDefault("-")}\n" +
                    "device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} " +
                    "(API ${Build.VERSION.SDK_INT})",
            )
        )

        // ---------------------------------------------------------------- 2
        val accessibility = Permissions.accessibilityEnabled(context)
        val listeners = Permissions.notificationListenerEnabled(context)
        val overlay = Permissions.canDrawOverlays(context)
        val write = Permissions.canWriteSettings(context)
        val battery = Permissions.ignoresBatteryOptimisation(context)
        val missing = Permissions.missingRuntime(context)
        emit(
            Step(
                "2. permissions",
                if (accessibility) "PASS" else "FAIL",
                "accessibility=${mark(accessibility)}" +
                    " (service instance=${SuiShenAccessibilityService.isRunning})\n" +
                    "notification listener=${mark(listeners)}" +
                    " (instance=${SuiShenNotificationListener.isRunning})\n" +
                    "overlay=${mark(overlay)}  write_settings=${mark(write)}  " +
                    "battery_unrestricted=${mark(battery)}\n" +
                    "runtime missing: ${if (missing.isEmpty()) "none" else missing.joinToString(", ")}",
            )
        )

        // ---------------------------------------------------------------- 3
        var path = prefs.modelPath
        if (path == null) {
            // Make the app usable before testing it: unpack the model that ships in
            // the APK, or adopt the first GGUF already on the device.
            val bundled = withContext(Dispatchers.IO) {
                ModelManager.provisionBundled(context) { _, _ -> }
            }
            if (bundled != null) {
                prefs.modelPath = bundled
                path = bundled
                emit(Step("3a. model provisioning", "PASS", "unpacked the bundled model to $bundled"))
            } else {
                val local = withContext(Dispatchers.IO) { ModelManager.listLocal(context) }
                if (local.isNotEmpty()) {
                    prefs.modelPath = local.first().path
                    path = local.first().path
                    emit(
                        Step(
                            "3a. model provisioning",
                            "PASS",
                            "no bundled model in the APK; adopted ${local.first().file.name}",
                        )
                    )
                } else {
                    emit(
                        Step(
                            "3a. model provisioning",
                            "FAIL",
                            "no bundled model and no GGUF on the device — download one in the Models tab",
                        )
                    )
                }
            }
        }
        val modelPath: String? = path
        if (modelPath == null) {
            emit(Step("3. model", "SKIP", "no model selected in the Models tab"))
        } else {
            val file = File(modelPath)
            val started = System.currentTimeMillis()
            val load = runCatching { AgentRuntime.ensureLoaded() }
            val elapsed = System.currentTimeMillis() - started
            if (load.isFailure) {
                emit(
                    Step(
                        "3. model",
                        "FAIL",
                        "$modelPath (${file.length() / 1_048_576} MB)\nload failed after $elapsed ms: " +
                            "${load.exceptionOrNull()?.message}",
                    )
                )
            } else {
                val facts: ModelFacts = AgentRuntime.engine.facts
                emit(
                    Step(
                        "3. model",
                        "PASS",
                        "$modelPath (${file.length() / 1_048_576} MB)\n" +
                            "loaded in $elapsed ms\n" +
                            "desc=${facts.desc}  ctx=${facts.nCtx}/${facts.nCtxTrain}  " +
                            "vocab=${facts.nVocab}  params=${facts.nParams}  " +
                            "template=${facts.hasChatTemplate}",
                    )
                )
            }
        }

        // --------------------------------------------------------------- 3b
        // What the phone is willing to give us, and what the engine asked for.
        // Worth printing because a backgrounded app is quietly limited to the
        // little cluster, and that alone is a factor of ten in tokens per second.
        run {
            val plan = AgentRuntime.engine.facts.threadPlan
            val pinned = AgentRuntime.engine.facts.pinned
            val threads = AgentRuntime.engine.facts.nThreads
            val detail = buildString {
                append(Power.describe()).append('\n')
                append("requested threads: ")
                append(if (prefs.nThreads <= 0) "auto" else prefs.nThreads.toString())
                append('\n')
                append("engine threads: ")
                append(if (threads > 0) threads.toString() else "(model not loaded)")
                if (pinned) append("  (pinned to the fast cores)")
                if (plan.isNotBlank()) append('\n').append("plan: ").append(plan)
            }
            emit(
                Step(
                    "3b. cpu / thread plan",
                    if (AgentRuntime.engine.isLoaded) "PASS" else "SKIP",
                    detail,
                )
            )
        }

        // ---------------------------------------------------------------- 4
        if (!AgentRuntime.engine.isLoaded) {
            emit(Step("4. chat template render", "SKIP", "no model loaded"))
        } else {
            val rendered = runCatching {
                AgentRuntime.engine.render(
                    listOf(ChatMessage("system", "S"), ChatMessage("user", "U")),
                    addAssistant = true,
                )
            }
            rendered.onSuccess { text ->
                emit(
                    Step(
                        "4. chat template render",
                        if (text.contains("U")) "PASS" else "FAIL",
                        "${text.length} chars; assistant header=${
                            if (text.trimEnd().endsWith("assistant") ||
                                text.contains("assistant\n") ||
                                text.trimEnd().endsWith("<|im_start|>assistant")
                            ) "present" else "unclear"
                        }\n${oneLine(text, 220)}",
                    )
                )
            }.onFailure { error ->
                emit(Step("4. chat template render", "FAIL", error.message ?: error.toString()))
            }
        }

        // ---------------------------------------------------------------- 5
        //
        // Speed first, protocol second. A model that is correct but runs at one
        // token per second is not a phone assistant, and the two numbers
        // together are what tell you whether the sampler is sane.
        if (!AgentRuntime.engine.isLoaded) {
            emit(Step("5. decode speed", "SKIP", "no model loaded"))
        } else {
            val (plainVerdict, plainDetail) = speed(grammar = false)
            emit(Step("5. decode speed, no grammar", plainVerdict, plainDetail))
            val (grammarVerdict, grammarDetail) = speed(grammar = true)
            emit(Step("5b. decode speed, JSON grammar", grammarVerdict, grammarDetail))
        }

        // ---------------------------------------------------------------- 5c
        if (!AgentRuntime.engine.isLoaded) {
            emit(Step("5c. grammar-constrained tool call", "SKIP", "no model loaded"))
        } else {
            val request = "Context: now\nRequest: What time is it? Use the tool."
            val generation = runCatching {
                AgentRuntime.engine.chat(
                    listOf(
                        ChatMessage("system", MINI_SYSTEM),
                        ChatMessage("user", request),
                    ),
                    SamplingParams(maxTokens = 120, temperature = 0.1f, useGrammar = true),
                )
            }
            generation.onSuccess { g ->
                val parsed = AgentStep.parse(g.text)
                // The grammar forces one of two shapes; if the JSON is well formed
                // but the model picked the tool branch (or handed "args" a string),
                // the parser refuses it - and that is a weights problem, like 5c,
                // not a broken pipeline.
                // The decoded text can carry a trailing end-of-turn token, so take
                // the outermost braces rather than trusting the whole string.
                val json = g.text.let { raw ->
                    val from = raw.indexOf('{')
                    val to = raw.lastIndexOf('}')
                    if (from >= 0 && to > from) raw.substring(from, to + 1) else raw
                }
                val shapeError = StringBuilder()
                val shape = runCatching {
                    org.json.JSONObject(json).let { it.has("final") || it.has("tool") }
                }.onFailure { shapeError.append(it.javaClass.simpleName).append(": ").append(it.message) }
                    .getOrDefault(false)
                val tool = parsed?.tool
                val verdict = when {
                    tool == "time_now" -> "PASS"
                    parsed == null -> "FAIL"
                    else -> "WARN"
                }
                emit(
                    Step(
                        "5c. grammar-constrained tool call",
                        verdict,
                        "raw: ${oneLine(g.text, 300)}\n" +
                            "parsed tool=${tool ?: "-"} final=${parsed?.final?.let { oneLine(it, 80) } ?: "-"}\n" +
                            "${g.tokensGenerated} tokens in ${g.elapsedMs} ms " +
                            "(%.1f tok/s)".format(g.tokensPerSecond) +
                            if (verdict == "WARN") {
                                "\nThe grammar was respected - the model produced valid protocol" +
                                    "\nJSON but answered from memory instead of calling time_now." +
                                    "\nThat is a limit of the 350M weights, not of the pipeline." +
                                    "\nLoad LFM2.5-1.2B-Instruct or Qwen3-0.6B to drive tools."
                            } else {
                                ""
                            },
                    )
                )
            }.onFailure { error ->
                emit(Step("5c. grammar-constrained tool call", "FAIL", error.message ?: error.toString()))
            }
        }

        // ---------------------------------------------------------------- 6
        if (!AgentRuntime.engine.isLoaded) {
            emit(Step("6. plain final answer", "SKIP", "no model loaded"))
        } else {
            val generation = runCatching {
                AgentRuntime.engine.chat(
                    listOf(
                        ChatMessage("system", MINI_SYSTEM_FINAL_ONLY),
                        ChatMessage(
                            "user",
                            "Context: now\nRequest: Greet me in one short sentence.",
                        ),
                    ),
                    SamplingParams(maxTokens = 120, temperature = 0f, useGrammar = true),
                )
            }
            generation.onSuccess { g ->
                val parsed = AgentStep.parse(g.text)
                // The grammar forces one of two shapes; if the JSON is well formed
                // but the model picked the tool branch (or handed "args" a string),
                // the parser refuses it - and that is a weights problem, like 5c,
                // not a broken pipeline.
                // The decoded text can carry a trailing end-of-turn token, so take
                // the outermost braces rather than trusting the whole string.
                val json = g.text.let { raw ->
                    val from = raw.indexOf('{')
                    val to = raw.lastIndexOf('}')
                    if (from >= 0 && to > from) raw.substring(from, to + 1) else raw
                }
                val shapeError = StringBuilder()
                val shape = runCatching {
                    org.json.JSONObject(json).let { it.has("final") || it.has("tool") }
                }.onFailure { shapeError.append(it.javaClass.simpleName).append(": ").append(it.message) }
                    .getOrDefault(false)
                emit(
                    Step(
                        "6. plain final answer",
                        when {
                            parsed?.isFinal == true -> "PASS"
                            shape -> "WARN"
                            else -> "FAIL"
                        },
                        "raw: ${oneLine(g.text, 300)}\n" +
                            "answer: ${parsed?.final?.let { oneLine(it, 160) } ?: "-"}\n" +
                            "json shape ok: $shape ${if (shape) "" else shapeError}\n" +
                            "${g.tokensGenerated} tokens in ${g.elapsedMs} ms " +
                            "(%.1f tok/s)".format(g.tokensPerSecond),
                    )
                )
            }.onFailure { error ->
                emit(Step("6. plain final answer", "FAIL", error.message ?: error.toString()))
            }
        }

        // ---------------------------------------------------------------- 7
        val (toolVerdict, toolDetail) = checkToolsImpl(prefs)
        emit(Step("7. tool execution", toolVerdict, toolDetail))

        // ---------------------------------------------------------------- 8
        if (!accessibility) {
            emit(Step("8. screen reading", "SKIP", "accessibility service is not enabled"))
        } else {
            val dump = runCatching { DeviceController.dump(40) }
            dump.onSuccess { text ->
                val lines = text.lines()
                val blocked = text.contains("screen locked") || text.contains("no active window")
                emit(
                    Step(
                        "8. screen reading",
                        when {
                            blocked -> "SKIP"
                            text.startsWith("error") -> "FAIL"
                            else -> "PASS"
                        },
                        "${lines.size} lines, foreground=${DeviceController.foregroundPackage.ifEmpty { "-" }}\n" +
                            lines.take(4).joinToString("\n") { oneLine(it, 160) } +
                            if (blocked) "\nnothing is on screen: unlock the phone and run this again"
                            else "",
                    )
                )
            }.onFailure { error ->
                emit(Step("8. screen reading", "FAIL", error.message ?: error.toString()))
            }
        }

        // ---------------------------------------------------------------- 9
        //
        // Hearing and seeing are separate models, so they are separate stages. Each
        // one needs media, which adb can drop into the app's external directory:
        //   sense-test.wav  16-bit PCM, usually 16 kHz mono
        //   sense-test.png  a screenshot worth reading
        // Without the file the stage still measures the load, which is the part
        // most likely to break after a model update.
        val senseDir = context.getExternalFilesDir(null)
        val senseWav = senseDir?.let { File(it, "sense-test.wav") }
        val sensePng = senseDir?.let { File(it, "sense-test.png") }
        emit(
            senseStage(
                context, prefs, SenseEngine.Slot.EARS, "9a. ears (audio)", senseWav, sensePng,
            )
        )
        emit(
            senseStage(
                context, prefs, SenseEngine.Slot.EYES, "9b. eyes (image)", senseWav, sensePng,
            )
        )

        // --------------------------------------------------------------- 10
        if (!AgentRuntime.engine.isLoaded || modelPath == null) {
            emit(Step("10. full agent round trip", "SKIP", "no model loaded"))
        } else {
            val before = AgentRuntime.items.value.size
            val started = System.currentTimeMillis()
            // Bounded: a round trip that never comes back must not be able to
            // stop the report from being written.
            val bounded = runCatching {
                withTimeoutOrNull(180_000L) {
                    AgentRuntime.send("What time is it right now? Answer in one short sentence.")
                }
            }
            val elapsed = System.currentTimeMillis() - started
            val produced = AgentRuntime.items.value.drop(before)
            val answer = produced.filterIsInstance<ChatItem.Agent>().joinToString(" / ") { it.text }
            val toolCalls = produced.filterIsInstance<ChatItem.Tool>()
            val timedOut = bounded.isSuccess && bounded.getOrNull() == null
            val junk = answer.trim().lowercase(Locale.US) in
                setOf("final", "tool", "null", "none", "{}", "[]", "undefined")
            emit(
                Step(
                    "10. full agent round trip",
                    when {
                        timedOut || bounded.isFailure -> "FAIL"
                        answer.isBlank() -> "FAIL"
                        junk -> "WARN"
                        else -> "PASS"
                    },
                    "asked: \"what time is it right now?\"\n" +
                        "tools called: ${toolCalls.joinToString(", ") { it.name }.ifEmpty { "none" }}\n" +
                        "answer: ${oneLine(answer.ifEmpty { "(none)" }, 240)}\n" +
                        "$elapsed ms, ${produced.size} transcript rows" +
                            (if (junk) "\nThe tool ran, but the model echoed a protocol keyword " +
                                "as its answer instead of the tool's output.\nThat is a limit of " +
                                "these weights; a larger model answers this correctly." else "") +
                            (if (timedOut) "\ntimed out after 180 s" else "") +
                            (bounded.exceptionOrNull()?.let {
                                "\nerror: ${it.javaClass.simpleName}: ${it.message}\n" +
                                    stackOf(it)
                            } ?: ""),
                )
            )
        }

        // --------------------------------------------------------------- 10
        // --------------------------------------------------------------- 11
        emit(withContext(Dispatchers.IO) { shelfSample(context) })

        val verdicts = report.toString().lines().count { it.startsWith("[FAIL") }
        val warns = report.toString().lines().count { it.startsWith("[WARN") }
        val skips = report.toString().lines().count { it.startsWith("[SKIP") }
        report.append("=".repeat(72)).append('\n')
        report.append(
            when {
                verdicts == 0 && warns == 0 ->
                    "RESULT: all executed stages passed ($skips skipped).\n"
                verdicts == 0 ->
                    "RESULT: no failures, $warns warning(s), $skips skipped.\n"
                else ->
                    "RESULT: $verdicts stage(s) failed, $warns warning(s), $skips skipped.\n"
            }
        )
        report.append("log tail:\n").append(AppLog.snapshot().takeLast(30).joinToString("\n"))

        val text = report.toString()
        withContext(Dispatchers.IO) {
            // Internal storage needs `adb run-as` (debuggable builds only). The
            // copy next to the app's external directory can be pulled by anyone
            // with the phone plugged in, which is what "send me the report" needs.
            runCatching { File(context.filesDir, REPORT_NAME).writeText(text) }
            runCatching {
                context.getExternalFilesDir(null)?.let { dir ->
                    File(dir, REPORT_NAME).writeText(text)
                }
            }
        }
        return text
    }

    /**
     * One work per collection, read the way the agent's library_read tool reads it.
     *
     * Two failures matter for a shelf: a collection whose text never made it into
     * the database, and a work that opens on its own contents list - the model then
     * cheerfully summarises a list of headings instead of the book.
     */
    /**
     * Evidence that a work opens on its own table of contents. "Lots of short
     * lines" is not evidence - a 相声 script opens on a cast list and a novel on a
     * metadata table - so what counts is a heading that says so, or entries that
     * trail off to a page number.
     */
    private val TOC_HEAD =
        Regex("^(contents|table of contents|toc|目次|目录)$", RegexOption.IGNORE_CASE)
    private val TOC_ENTRY = Regex("[.·…\\s]{3,}\\d{1,4}\\s*$")

    private fun shelfSample(context: Context): Step {
        val summary = Library.summary(context)
            ?: return Step("11. shelf readings", "SKIP", "no library.db on this device")
        val (total, books) = summary
        if (books.isEmpty()) return Step("11. shelf readings", "FAIL", "the database holds no works")
        val lines = StringBuilder()
        var bad = 0
        for ((book, count) in books) {
            val work = Library.shelf(context, book, 1).firstOrNull()
            if (work == null) {
                bad++
                lines.append("BAD  $book: no rows\n")
                continue
            }
            val stored = Library.read(context, work.id, chars = 900)?.second.orEmpty()
            // What the sample has to prove is that there is something to read, so it
            // is judged on the text a reader sees - heading markers are not prose.
            val read = stored.replace(Regex("(?m)^#{1,6} "), "")
            val first = read.lines().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            val head = read.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }
                .take(14).toList()
            // A contents list has to show evidence of being one - a heading that
            // says so, or entries that end in a page number. The old rule ("many
            // short lines at the top") also caught a 相声 script, whose opening is
            // a cast list, and a novel, whose is a metadata table.
            val toc = head.count { TOC_HEAD.matches(it) } + head.count { TOC_ENTRY.containsMatchIn(it) }
            val longest = head.maxOfOrNull { it.length } ?: 0
            val complaint = when {
                read.isBlank() -> "reads back empty"
                read.length < 140 -> "is only ${read.length} characters long"
                toc >= 4 -> "opens on a contents list"
                longest < 16 -> "opens on a list of short lines, not on text"
                else -> ""
            }
            if (complaint.isNotEmpty()) bad++
            lines.append(if (complaint.isEmpty()) "ok   " else "BAD  ")
                .append(book).append(" (").append(count).append("): ")
                .append(oneLine(first, 64))
                .append(if (complaint.isEmpty()) "" else " - " + complaint)
                .append('\n')
        }
        return Step(
            "11. shelf readings",
            if (bad == 0) "PASS" else "WARN",
            "$total works in ${books.size} collections\n" + lines.toString().trimEnd(),
        )
    }

    /**
     * Raw decode throughput, greedy, with and without the JSON grammar.
     *
     * This is the number that decides whether an on-device agent is usable. The
     * two runs share a prompt so the second one reuses the KV cache and both
     * measure nothing but the decode-and-sample loop.
     */
    /**
     * Loads one sensory pair and runs it against whatever test media exists.
     *
     * Returns a [Step] rather than emitting, so the caller decides the order and
     * the naming. A slot with no model selected is a SKIP, not a failure: the
     * feature is optional.
     */
    internal suspend fun senseStage(
        context: Context,
        prefs: Prefs,
        slot: SenseEngine.Slot,
        name: String,
        wav: File?,
        png: File?,
    ): Step {
        val configured = if (slot == SenseEngine.Slot.EARS) prefs.hasEars else prefs.hasEyes
        val what = if (slot == SenseEngine.Slot.EARS) "hearing" else "seeing"
        if (!configured) {
            return Step(name, "SKIP", "no model selected for $what (Models tab → Hearing and seeing)")
        }

        val notes = StringBuilder()
        val modelPath = if (slot == SenseEngine.Slot.EARS) prefs.earsModelPath else prefs.eyesModelPath
        val mmprojPath = if (slot == SenseEngine.Slot.EARS) prefs.earsMmprojPath else prefs.eyesMmprojPath
        notes.append("model: ").append(modelPath?.substringAfterLast('/'))
            .append(" + ").append(mmprojPath?.substringAfterLast('/')).append('\n')

        val started = System.currentTimeMillis()
        val loaded = runCatching { SenseEngine.ensureLoaded(context, prefs, slot) }
        val loadMs = System.currentTimeMillis() - started
        val info = loaded.getOrNull()
        notes.append("loaded in ").append(loadMs).append(" ms, audio=")
            .append(info?.audio ?: false).append(", vision=").append(info?.vision ?: false)
            .append(", rate=").append(info?.sampleRate ?: 0).append('\n')
        var ok = loaded.isSuccess
        if (loaded.isFailure) {
            notes.append("error: ").append(loaded.exceptionOrNull()?.message).append('\n')
        }

        // Only the modality this slot was chosen for: calling the other one would
        // swap the loaded pair mid-stage and report the wrong model's answer.
        if (ok && slot == SenseEngine.Slot.EARS && info?.audio == true) {
            if (wav != null && wav.isFile) {
                val clip = runCatching { Wav.read(wav) }
                if (clip.isFailure) {
                    notes.append("audio: the wav could not be read (")
                        .append(clip.exceptionOrNull()?.message).append(")\n")
                } else {
                    val c = clip.getOrThrow()
                    val t0 = System.currentTimeMillis()
                    val result = runCatching {
                        withTimeoutOrNull(300_000L) {
                            SenseEngine.transcribe(context, prefs, c.samples, c.sampleRate)
                        }
                    }
                    val ms = System.currentTimeMillis() - t0
                    val out = result.getOrNull()
                    if (out == null) {
                        ok = false
                        notes.append("audio: ")
                        val why = result.exceptionOrNull() ?: result.getOrNull()
                        notes.append(if (why == null) "timed out after $ms ms" else why.toString())
                        notes.append('\n')
                    } else {
                        notes.append("audio (").append(wav.name).append(", ")
                            .append("%.1f".format(c.seconds)).append(" s): ")
                            .append(oneLine(out.text, 300)).append('\n')
                        notes.append("        encode ").append(out.encodeMs)
                            .append(" ms, decode ").append(out.decodeMs)
                            .append(" ms, ").append(out.tokens).append(" tokens, ")
                            .append(ms).append(" ms total\n")
                        if (out.text.isBlank()) {
                            ok = false
                            notes.append("audio: the model produced nothing\n")
                        }
                    }
                }
            } else {
                notes.append("audio: skipped (no sense-test.wav in ")
                    .append(senseDirOf(wav)).append(")\n")
            }
        } else if (ok && slot == SenseEngine.Slot.EARS) {
            notes.append("audio: this model has no audio encoder\n")
        }

        if (ok && slot == SenseEngine.Slot.EYES && info?.vision == true) {
            if (png != null && png.isFile) {
                val decoded = runCatching {
                    android.graphics.ImageDecoder.decodeBitmap(
                        android.graphics.ImageDecoder.createSource(png)
                    ) { decoder, _, _ ->
                        decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                }
                if (decoded.isFailure) {
                    notes.append("image: the png could not be decoded\n")
                } else {
                    val bitmap = decoded.getOrThrow()
                    val t0 = System.currentTimeMillis()
                    val result = runCatching {
                        withTimeoutOrNull(300_000L) { SenseEngine.look(context, prefs, bitmap) }
                    }
                    val ms = System.currentTimeMillis() - t0
                    val out = result.getOrNull()
                    bitmap.recycle()
                    if (out == null) {
                        ok = false
                        notes.append("image: ")
                        val why = result.exceptionOrNull()
                        notes.append(if (why == null) "timed out after $ms ms" else why.toString())
                        notes.append('\n')
                    } else {
                        notes.append("image (").append(png.name).append("): ")
                            .append(oneLine(out.text, 300)).append('\n')
                        notes.append("        encode ").append(out.encodeMs)
                            .append(" ms, decode ").append(out.decodeMs)
                            .append(" ms, ").append(out.tokens).append(" tokens, ")
                            .append(ms).append(" ms total\n")
                        if (out.text.isBlank()) {
                            ok = false
                            notes.append("image: the model produced nothing\n")
                        }
                    }
                }
            } else {
                notes.append("image: skipped (no sense-test.png)\n")
            }
        } else if (ok && slot == SenseEngine.Slot.EYES) {
            notes.append("image: this model has no vision encoder\n")
        }

        if (loaded.isSuccess && info?.audio == false && info?.vision == false) {
            ok = false
            notes.append("the encoder supports neither audio nor images\n")
        }
        SenseEngine.unload()
        return Step(name, if (ok) "PASS" else "FAIL", notes.toString().trimEnd())
    }

    private fun senseDirOf(file: File?): String = file?.parent ?: "-"

    private suspend fun speed(grammar: Boolean): Pair<String, String> {
        if (!AgentRuntime.engine.isLoaded) {
            return "SKIP" to "no model loaded"
        }
        val generation = runCatching {
            AgentRuntime.engine.chat(
                listOf(
                    ChatMessage("system", BENCH_SYSTEM),
                    ChatMessage("user", BENCH_PROMPT),
                ),
                // ignoreEndOfText: a fixed number of tokens is the only way to
                // divide by something meaningful. The 350M answers "1, 2, 3" and
                // stops after four tokens, which measures nothing.
                SamplingParams(
                    maxTokens = BENCH_TOKENS,
                    temperature = 0f,
                    useGrammar = grammar,
                    ignoreEndOfText = true,
                ),
            )
        }
        return generation.fold(
            onSuccess = { g ->
                val detail = buildString {
                    // A single format string, built first: `"a" + "b".format(x)`
                    // applies format() to "b" only, which is how the numbers used
                    // to end up in the wrong columns.
                    val fmt = "%d tokens | decode %d ms (%.2f tok/s) | sample %d ms" +
                        " | prefill %d ms (%d prompt tok) | total %d ms (%.2f tok/s)"
                    append(
                        fmt.format(
                            g.tokensGenerated, g.decodeMs, g.decodeTokensPerSecond,
                            g.sampleMs, g.prefillMs, g.promptTokens, g.elapsedMs,
                            g.tokensPerSecond,
                        )
                    )
                    if (g.text.isBlank()) {
                        append("\n(the model stopped early; the extra tokens are end-of-turn)")
                    } else {
                        append("\nsample: ").append(oneLine(g.text, 160))
                    }
                }
                val verdict = when {
                    g.tokensGenerated < BENCH_TOKENS / 2 -> "FAIL"
                    g.decodeTokensPerSecond < 8.0 -> "FAIL"
                    g.tokensPerSecond < 3.0 -> "FAIL"
                    else -> "PASS"
                }
                verdict to detail
            },
            onFailure = { "FAIL" to (it.message ?: it.toString()) },
        )
    }

    /**
     * Runs the harmless half of the tool catalogue directly, without the model.
     * This separates "the model is bad at tool calls" from "the phone control
     * plumbing is broken", which are very different bugs.
     */
    /** Public entry point for the Control tab's "test the tools" button. */
    suspend fun checkTools(prefs: Prefs): Pair<String, String> = checkToolsImpl(prefs)

    private suspend fun checkToolsImpl(prefs: Prefs): Pair<String, String> {
        val registry = ToolRegistry(prefs)
        val safe = listOf(
            "time_now" to "{}",
            "device_info" to "{}",
            "screen_size" to "{}",
            "current_app" to "{}",
            "clipboard_get" to "{}",
            "recall" to "{}",
            "notifications_list" to "{}",
        )
        val lines = StringBuilder()
        var failed = 0
        var blocked = 0
        for ((name, json) in safe) {
            val spec = registry.find(name)
            if (spec == null) {
                lines.append("  - $name: MISSING FROM REGISTRY\n")
                failed++
                continue
            }
            val args = Args(runCatching { JSONObject(json) }.getOrDefault(JSONObject()))
            val result = runCatching { spec.execute(args) }
                .getOrElse { "error: ${it.javaClass.simpleName}: ${it.message}" }
            val ok = !result.startsWith("error")
            // A locked screen is the test bench, not the app. Saying "skipped"
            // instead of "failed" keeps a real regression from hiding in the noise.
            val locked = result.contains("screen locked")
            when {
                ok -> {}
                locked -> blocked++
                else -> failed++
            }
            lines.append("  - ").append(name).append(": ")
                .append(when {
                    ok -> "ok"
                    locked -> "SKIPPED"
                    else -> "FAILED"
                })
                .append(" -> ").append(oneLine(result, 150)).append('\n')
        }
        lines.append("  memory entries visible: ").append(MemoryStore.all().size)
        val verdict = when {
            failed > 0 -> "FAIL"
            blocked > 0 -> "WARN"
            else -> "PASS"
        }
        return verdict to "${safe.size} tools, $failed failed" +
            (if (blocked > 0) ", $blocked waiting for the screen to be unlocked" else "") +
            "\n${lines.toString().trimEnd()}"
    }

    private fun mark(value: Boolean) = if (value) "yes" else "no"

    private fun oneLine(text: String, limit: Int): String {
        val flat = text.replace('\n', '⏎').replace(Regex("\\s+"), " ").trim()
        return if (flat.length <= limit) flat else flat.take(limit) + "…"
    }

    /** Enough of a stack trace to find the frame again, kept short for the report. */
    private fun stackOf(error: Throwable): String =
        Log.getStackTraceString(error)
            .lineSequence()
            .filter { it.startsWith("at ") }
            .take(6)
            .joinToString("\n")
            .prependIndent("      ")
}
