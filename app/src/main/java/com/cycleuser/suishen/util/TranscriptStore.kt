package com.cycleuser.suishen.util

import android.content.Context
import com.cycleuser.suishen.agent.ChatItem
import com.cycleuser.suishen.llm.ChatMessage
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * The conversation as it survives a process death.
 *
 * The shelf remembers the page you were on and a note outlives the app, but
 * until now the chat did not: swipe the app away and every answer you had waited
 * ten seconds for was gone, which makes the whole app feel like a demo. Both
 * halves are stored here - the rows the screen shows and the messages the model
 * is given - because restoring only the picture would leave the model unable to
 * answer a follow-up about what it just said.
 *
 * Writes are debounced. A turn appends a dozen rows in a second and each one
 * hitting the flash would be wasteful; the pause after the last change is when
 * the truth is written.
 *
 * Everything is capped. A tool result can be a whole screen of text and a long
 * session can carry hundreds of them, so the file keeps the most recent rows and
 * trims the long middle: a transcript that eats the storage is worse than one
 * that forgets the boring parts.
 */
object TranscriptStore {

    private const val FILE = "chat_transcript.json"
    private const val SAVE_DEBOUNCE_MS = 700L
    private const val MAX_ROWS = 240

    /** A single stored field. Screen dumps are the only thing that reaches this. */
    private const val MAX_FIELD = 6_000

    /** Rough byte ceiling for the whole file. */
    private const val MAX_BYTES = 3_000_000

    /** What was on disk, or null when there was nothing worth restoring. */
    class Restored(
        val items: List<ChatItem>,
        val history: List<ChatMessage>,
        val systemPrompt: String,
        val tools: Set<String>,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pending: Job? = null

    /** The file's own lock: only one writer at a time, so no half-written file. */
    private val writeLock = Any()

    /**
     * Read the last saved conversation.
     *
     * Called once at startup, before anything can append. A file that does not
     * parse is treated as no conversation at all: the app must start, and a
     * transcript is not worth a crash loop.
     */
    fun restore(context: Context): Restored? {
        val file = File(context.filesDir, FILE)
        if (!file.exists()) return null
        val parsed = runCatching {
            val root = JSONObject(file.readText())
            val rows = root.optJSONArray("rows") ?: JSONArray()
            val items = mutableListOf<ChatItem>()
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                when (row.optString("k")) {
                    "u" -> items.add(ChatItem.User(row.optString("t")))
                    "a" -> items.add(ChatItem.Agent(row.optString("t")))
                    "t" -> items.add(
                        ChatItem.Tool(
                            row.optString("n"),
                            row.optString("a"),
                            row.optString("r"),
                        ),
                    )

                    "n" -> items.add(ChatItem.Note(row.optString("t"), row.optBoolean("e")))
                }
            }
            val history = mutableListOf<ChatMessage>()
            root.optJSONArray("history")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val msg = arr.optJSONObject(i) ?: continue
                    history.add(ChatMessage(msg.optString("role"), msg.optString("content")))
                }
            }
            val tools = mutableListOf<String>()
            root.optJSONArray("tools")?.let { arr ->
                for (i in 0 until arr.length()) tools.add(arr.optString(i))
            }
            if (items.isEmpty() && history.isEmpty()) null
            else Restored(items, history, root.optString("system"), tools.toSet())
        }.fold(
            onSuccess = { it },
            onFailure = {
                AppLog.w("transcript", "unreadable, starting fresh: ${it.message}")
                null
            },
        )
        if (parsed != null) {
            AppLog.i("transcript", "restored ${parsed.items.size} rows, ${parsed.history.size} turns")
        }
        return parsed
    }

    /**
     * Read the last conversation without making the app wait for it.
     *
     * Called from Application.onCreate, where a slow flash read would show up as
     * a slow launch. The answer arrives on the main thread, and the caller decides
     * whether it still wants it - a first message sent before it lands wins.
     */
    fun loadAsync(context: Context, onReady: (Restored) -> Unit) {
        val app = context.applicationContext
        scope.launch {
            val restored = restore(app) ?: return@launch
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { onReady(restored) }
        }
    }

    /** Queue a save of the current state; a burst of changes collapses into one write. */
    fun scheduleSave(
        context: Context,
        items: List<ChatItem>,
        history: List<ChatMessage>,
        systemPrompt: String,
        tools: Set<String>,
    ) {
        val app = context.applicationContext
        val snapshotItems = items.toList()
        val snapshotHistory = history.toList()
        pending?.cancel()
        pending = scope.launch {
            delay(SAVE_DEBOUNCE_MS)
            write(app, snapshotItems, snapshotHistory, systemPrompt, tools)
        }
    }

    /** Drop the saved conversation (a new chat), without waiting for the debounce. */
    fun clear(context: Context) {
        val app = context.applicationContext
        pending?.cancel()
        pending = scope.launch {
            runCatching { File(app.filesDir, FILE).delete() }
                .onFailure { AppLog.w("transcript", "could not clear: ${it.message}") }
        }
    }

    private fun write(
        context: Context,
        items: List<ChatItem>,
        history: List<ChatMessage>,
        systemPrompt: String,
        tools: Set<String>,
    ) {
        val root = JSONObject()
        val rows = JSONArray()
        items.takeLast(MAX_ROWS).forEach { item ->
            val row = JSONObject()
            when (item) {
                is ChatItem.User -> row.put("k", "u").put("t", cut(item.text))
                is ChatItem.Agent -> row.put("k", "a").put("t", cut(item.text))
                is ChatItem.Tool -> row.put("k", "t")
                    .put("n", item.name).put("a", cut(item.args)).put("r", cut(item.result))

                is ChatItem.Note -> row.put("k", "n").put("t", cut(item.text))
                    .put("e", item.error)
            }
            rows.put(row)
        }
        val turns = JSONArray()
        history.forEach {
            turns.put(JSONObject().put("role", it.role).put("content", cut(it.content)))
        }
        val toolNames = JSONArray()
        tools.forEach { toolNames.put(it) }
        root.put("rows", rows)
            .put("history", turns)
            .put("tools", toolNames)
            .put("system", systemPrompt)

        // A conversation longer than the ceiling loses its oldest turns first:
        // the model only needs enough context to keep up, and the user only ever
        // reads the recent part.
        var json = root.toString()
        while (json.toByteArray().size > MAX_BYTES && turns.length() > 4) {
            turns.remove(1)
            json = root.toString()
        }

        val file = File(context.filesDir, FILE)
        val temp = File(context.filesDir, "$FILE.tmp")
        synchronized(writeLock) {
            runCatching {
                temp.writeText(json)
                // The saved conversation is never deleted before a replacement is
                // in place. Renaming over an existing file is refused on some
                // filesystems, and the old fallback deleted the real file first:
                // a crash in that gap cost the whole chat, which is the one thing
                // this file exists to prevent. The copy is the fallback now.
                if (!temp.renameTo(file)) temp.copyTo(file, overwrite = true)
                Unit
            }.onFailure { AppLog.w("transcript", "save failed: ${it.message}") }
            runCatching { temp.delete() }
        }
    }

    private fun cut(text: String): String =
        if (text.length <= MAX_FIELD) text else text.take(MAX_FIELD) + "\n…[trimmed]"
}
