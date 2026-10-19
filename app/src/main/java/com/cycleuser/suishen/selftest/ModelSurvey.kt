package com.cycleuser.suishen.selftest

import android.content.Context
import android.os.Debug
import com.cycleuser.suishen.llm.ChatMessage
import com.cycleuser.suishen.llm.LlamaEngine
import com.cycleuser.suishen.llm.ModelManager
import com.cycleuser.suishen.llm.SamplingParams
import com.cycleuser.suishen.llm.SenseEngine
import com.cycleuser.suishen.util.AppLog
import com.cycleuser.suishen.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Runs every model that is physically on this phone, one after another.
 *
 * The self-test measures the model you happen to have selected; this one answers a
 * different question - "is each file in files/models actually usable here, and how
 * fast is it". That matters because the interesting failures are per-weight: a
 * quantisation that loads but mangles the chat template, a 4B model that fits until
 * the KV cache is allocated, a vision build that answers in the wrong script.
 *
 * Each model gets its own engine and is unloaded before the next one starts, so the
 * sum of their sizes never has to fit in memory at once.
 */
object ModelSurvey {

    private const val TAG = "survey"
    const val REPORT_NAME = "model-survey.txt"

    /** Small enough that even a 4B model plus its cache fits next to the UI. */
    private const val SURVEY_CTX = 4096

    data class Row(val name: String, val verdict: String, val detail: String)

    /** Worst verdict wins, so one bad role marks the file bad. */
    private val VERDICT_SEVERITY = mapOf("PASS" to 0, "SKIP" to 1, "WARN" to 2, "FAIL" to 3)

    private fun mb(): Long = Debug.getNativeHeapAllocatedSize() / 1_048_576

    suspend fun run(
        context: Context,
        prefs: Prefs,
        onRow: (Row) -> Unit = {},
    ): String {
        val local = withContext(Dispatchers.IO) { ModelManager.listLocal(context) }
        val senseDir = context.getExternalFilesDir(null)
        val wav = senseDir?.let { File(it, "sense-test.wav") }
        val png = senseDir?.let { File(it, "sense-test.png") }

        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val report = StringBuilder()
        report.append("SuiShen model survey · ").append(stamp).append('\n')
        report.append("memory ").append(Runtime.getRuntime().maxMemory() / 1_048_576)
            .append(" MB heap cap · native in use ").append(mb()).append(" MB\n")
        if (local.isEmpty()) {
            report.append("\nno GGUF files in files/models - download one in the Models tab\n")
            return save(context, report.toString())
        }

        var passed = 0
        var warned = 0
        var failed = 0
        for (model in local) {
            val path = model.file.absolutePath
            val role = when (path) {
                prefs.earsModelPath -> SenseEngine.Slot.EARS
                prefs.eyesModelPath -> SenseEngine.Slot.EYES
                else -> null
            }
            // The two sense models are multimodal: without their projector they are
            // a language model that has never seen the modality they were chosen for.
            // Every file is asked the language question, and the two files the app
            // uses for hearing and seeing are also asked it the way they are actually
            // used - with their projector and a real clip or picture. The model that
            // drives the chat is the same file as the one that drives the eyes, so a
            // survey that picked one role per file would never have checked that the
            // agent model can still hold a conversation.
            val rows = mutableListOf(textModel(path, prefs))
            if (role != null) {
                val label = if (role == SenseEngine.Slot.EARS) "ears" else "eyes"
                val step = SelfTest.senseStage(context, prefs, role, label, wav, png)
                rows.add(
                    Row(
                        model.file.name, step.verdict,
                        step.detail + "\n(used as this app's " +
                            role.name.lowercase(Locale.US) + " model)",
                    )
                )
            }
            val row = Row(
                model.file.name,
                rows.maxBy { VERDICT_SEVERITY[it.verdict] ?: 0 }.verdict,
                rows.joinToString("\n") { r ->
                    if (rows.size == 1) r.detail else "[${r.verdict}] ${r.detail}"
                },
            )
            when (row.verdict) {
                "PASS" -> passed++
                "WARN" -> warned++
                else -> failed++
            }
            AppLog.i(TAG, "[${row.verdict}] ${row.name}")
            onRow(row)
            report.append("\n[${row.verdict}] ${row.name}\n")
            row.detail.lines().forEach { report.append("       ").append(it).append('\n') }
        }
        report.append("\n==> $passed passed, $warned warned, $failed failed " +
                "of ${local.size} models\n")
        return save(context, report.toString())
    }

    private suspend fun textModel(path: String, prefs: Prefs): Row {
        val name = path.substringAfterLast('/')
        val engine = LlamaEngine()
        val detail = StringBuilder()
        val sizeMb = File(path).length() / 1_048_576
        var verdict = "FAIL"
        try {
            val started = System.currentTimeMillis()
            val facts = engine.load(path, SURVEY_CTX, prefs.nThreads, prefs.nBatch)
            detail.append("${sizeMb} MB, loaded in ${System.currentTimeMillis() - started} ms")
            detail.append("\nctx ${facts.nCtx}/${facts.nCtxTrain}  vocab ${facts.nVocab}  " +
                    "params ${facts.nParams}  template=${facts.hasChatTemplate}")
            detail.append("\nnative heap after load: ${mb()} MB")

            val plain = runCatching {
                engine.chat(
                    listOf(
                        ChatMessage("system", SelfTest.BENCH_SYSTEM),
                        ChatMessage("user", SelfTest.BENCH_PROMPT),
                    ),
                    SamplingParams(
                        maxTokens = SelfTest.BENCH_TOKENS,
                        temperature = 0f,
                        useGrammar = false,
                        ignoreEndOfText = true,
                    ),
                )
            }
            plain.onSuccess { g ->
                val perSecond = if (g.decodeMs > 0) g.tokensGenerated * 1000.0 / g.decodeMs else 0.0
                detail.append("\ndecode %.1f tok/s (prefill %d tok in %d ms)".format(
                    perSecond, g.promptTokens, g.prefillMs))
            }.onFailure { error ->
                detail.append("\ndecode failed: ${error.message}")
            }

            val english = generate(engine, "Reply with exactly one word: OK")
            val chinese = generate(engine, "用一句话介绍你自己，不要超过二十个字。")
            detail.append("\nen: ${oneLine(english.getOrDefault("«failed: ${english.exceptionOrNull()?.message}»"), 120)}")
            detail.append("\nzh: ${oneLine(chinese.getOrDefault("«failed: ${chinese.exceptionOrNull()?.message}»"), 120)}")

            val structured = runCatching {
                engine.chat(
                    listOf(
                        ChatMessage("system", "Reply with one JSON object only."),
                        ChatMessage("user", "Say hello. Use {\"final\":\"...\"}."),
                    ),
                    SamplingParams(maxTokens = 96, temperature = 0f, useGrammar = true),
                )
            }
            structured.onSuccess { g ->
                detail.append("\njson: ${oneLine(g.text, 160)}")
            }.onFailure { error ->
                detail.append("\njson: failed (${error.message})")
            }

            val loaded = engine.isLoaded
            val answered = english.isSuccess && english.getOrDefault("").isNotBlank() &&
                chinese.isSuccess && chinese.getOrDefault("").isNotBlank()
            verdict = when {
                !loaded -> "FAIL"
                !answered -> "WARN"
                plain.isFailure -> "WARN"
                else -> "PASS"
            }
            if (!answered && loaded) {
                verdict = "WARN"
                detail.append("\nthe model loads but did not answer both prompts")
            }
        } catch (t: Throwable) {
            detail.append("load failed: ${t.message}")
            verdict = "FAIL"
        } finally {
            engine.unload()
        }
        return Row(name, verdict, detail.toString())
    }

    private suspend fun generate(engine: LlamaEngine, prompt: String): Result<String> =
        runCatching {
            engine.chat(
                listOf(
                    ChatMessage("system", "You are a helpful assistant. Answer in plain text."),
                    ChatMessage("user", prompt),
                ),
                SamplingParams(maxTokens = 72, temperature = 0.2f, useGrammar = false),
            ).text.trim()
        }

    private fun oneLine(text: String, max: Int): String {
        val flat = text.replace("\n", "⏎").replace("\r", "").trim()
        return if (flat.length <= max) flat else flat.take(max) + "…"
    }

    private fun save(context: Context, text: String): String {
        runCatching { File(context.filesDir, REPORT_NAME).writeText(text) }
        runCatching {
            context.getExternalFilesDir(null)?.let { dir ->
                File(dir, REPORT_NAME).writeText(text)
            }
        }
        return text
    }
}
