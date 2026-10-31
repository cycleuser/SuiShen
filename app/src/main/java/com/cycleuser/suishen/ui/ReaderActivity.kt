package com.cycleuser.suishen.ui

import android.content.Intent
import android.os.Bundle
import android.text.Spannable
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.widget.EditText
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.cycleuser.suishen.R
import com.cycleuser.suishen.databinding.ActivityReaderBinding
import com.cycleuser.suishen.library.Library
import com.cycleuser.suishen.library.Notes
import com.cycleuser.suishen.service.NarrationService
import com.cycleuser.suishen.util.Narration
import com.cycleuser.suishen.util.ReaderTts
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A work, full screen, selectable, with its place remembered.
 *
 * Long-pressing text brings the usual copy bar plus three of ours: ask the model
 * about the passage, keep it as a note, or send the whole passage to the chat. The
 * point is that reading and talking about what you read are the same screen.
 */
class ReaderActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_WORK_ID = "work_id"
        private const val MENU_ASK = 1001
        private const val MENU_NOTE = 1002
        private const val MENU_CHAT = 1003
        private const val MENU_READ = 1004
        private const val TAP_MS = 280
        private const val TAP_SLOP_SQ = 48f * 48f
        private val HEADING_MARK = Regex("^#{1,6}\\s*")
    }

    private lateinit var binding: ActivityReaderBinding
    private var work: Library.Work? = null
    private var body: String = ""
    private var savedOffset = 0
    /** Characters shown at once; the rest loads on scroll for very long works. */
    private var windowStart = 0
    private var windowEnd = 0
    private var reader: ReaderTts? = null
    private var highlightFrom = 0
    private var highlightTo = 0

    /** Where the last long-press selection started, so read-aloud keeps its place. */
    private var lastSelectionStart = 0

    /** The sentence the pill is currently attached to. */
    private var selectedQuote = ""

    /** Which chunk the engine is on, so a skip can count from it. */
    private var spokenIndex = 0

    /**
     * Whether there is a reading in progress, paused included.
     *
     * Paused is still "in progress": the notification stays up with a play button
     * on it, because a pause taken in a corridor is meant to be resumed an hour
     * later without hunting for the book again.
     */
    private var narrationOpen = false

    /**
     * The page, seen from the notification, the lock screen and a headset.
     *
     * Every button out there does the same thing its twin on the page does, so
     * the highlight, the scroll and the progress line follow a press made in the
     * tray as closely as they follow a thumb.
     */
    private val narrationControl = object : Narration.Control {
        override val open: Boolean get() = narrationOpen
        override val playing: Boolean get() = reader?.isSpeaking == true
        override val title: String
            get() = work?.label()?.takeIf { it.isNotBlank() } ?: getString(R.string.app_name)
        override val line: String
            get() = reader?.chunk(spokenIndex)?.text?.trim()?.take(180).orEmpty()

        override fun toggle() {
            val r = reader ?: return
            if (r.isSpeaking) {
                r.pause()
                reflectPlayState(playing = false)
            } else {
                r.resume()
                reflectPlayState(playing = true)
            }
        }

        override fun skip(delta: Int) {
            val r = reader ?: return
            val target = (spokenIndex + delta).coerceAtLeast(0)
            if (r.chunk(target) == null) return
            if (r.isSpeaking) r.start(target) else r.seek(target)
            spokenIndex = target
            r.chunk(target)?.let { highlight(it.start, it.end) }
            Narration.update()
        }

        override fun close() {
            reader?.pause()
            narrationOpen = false
            reflectPlayState(playing = false)
            clearHighlight()
            hidePill()
        }
    }

    /**
     * A stored work marks its headings with markdown ("## Part I Writing"). That
     * is structure, not prose: the marker is stripped before anything measures
     * offsets - the speech chunks, the reading position and the sentence picker
     * all count characters in [body] - and the range is kept so the line can be
     * set in display type.
     */
    private val headingRanges = mutableListOf<IntRange>()

    /**
     * Take the markdown heading marks out of a whole book and remember where the
     * headings ended up.
     *
     * A pass over every character of the text - half a million in a long one -
     * so it runs off the main thread. On it this was the freeze between tapping a
     * book and seeing a page.
     */
    private fun stripHeadings(text: String): Pair<String, MutableList<IntRange>> {
        val out = StringBuilder(text.length)
        val headings = mutableListOf<IntRange>()
        val lines = text.split("\n")
        for ((index, line) in lines.withIndex()) {
            val marker = HEADING_MARK.find(line)
            if (marker != null) {
                val start = out.length
                out.append(line.removeRange(marker.range))
                if (out.length > start) headings.add(start until out.length)
            } else {
                out.append(line)
            }
            if (index != lines.lastIndex) out.append('\n')
        }
        return out.toString() to headings
    }


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReaderBinding.inflate(layoutInflater)
        setContentView(binding.root)
        com.cycleuser.suishen.util.Insets.apply(binding.root)

        val id = intent.getLongExtra(EXTRA_WORK_ID, 0L)
        binding.readerToolbar.setNavigationOnClickListener { finish() }
        applyPaper()
        binding.readerToolbar.inflateMenu(R.menu.reader_menu)
        binding.readerToolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_reader_notes -> {
                    startActivity(Intent(this, NotesActivity::class.java))
                    true
                }
                R.id.action_reader_play -> {
                    toggleSpeech()
                    true
                }
                R.id.action_reader_bigger -> {
                    setTextSize(readingSize() + 1f)
                    true
                }
                R.id.action_reader_smaller -> {
                    setTextSize(readingSize() - 1f)
                    true
                }
                R.id.action_reader_theme -> {
                    pickPaper()
                    true
                }
                else -> false
            }
        }

        lifecycleScope.launch {
            // Opening a book means reading it out of the database, making a pass
            // over every character of it for the headings, and splitting all of it
            // again into sentences for reading aloud. On the main thread that was a
            // multi-second freeze on the very screen that is supposed to be calm,
            // so every one of those passes now runs away from it, and the status
            // line says what is happening while it does.
            binding.readerStatus.setText(R.string.reader_loading)
            val pair = withContext(Dispatchers.IO) { Library.text(this@ReaderActivity, id) }
            if (pair == null) {
                binding.readerStatus.text = getString(R.string.reader_missing)
                return@launch
            }
            val (w, text) = pair
            work = w
            val (cleaned, headings) = withContext(Dispatchers.IO) { stripHeadings(text) }
            body = cleaned
            headingRanges.clear()
            headingRanges.addAll(headings)
            binding.readerToolbar.title = w.label()
            binding.readerStatus.text = getString(R.string.reader_status, w.book, body.length)
            savedOffset = withContext(Dispatchers.IO) { Notes.progress(this@ReaderActivity, w.id) }
                .coerceIn(0, (body.length - 1).coerceAtLeast(0))
            // Where it was left, not where it starts: the window begins at the saved
            // offset, so the line that was on screen when the book closed is the
            // first line when it opens again.
            showWindow(savedOffset)
            val plan = withContext(Dispatchers.IO) { ReaderTts.split(body) }
            reader = ReaderTts(
                context = this@ReaderActivity,
                onChunk = { index -> onChunk(index) },
                onFinished = {
                    runOnUiThread {
                        narrationOpen = false
                        Narration.detach(this@ReaderActivity)
                        reflectPlayState(playing = false)
                        clearHighlight()
                        setJustified(true)
                    }
                },
            ).also { it.setChunks(plan) }
        }

        installSelectionActions()
        installPill()
        binding.readerText.textSize = readingSize()
        binding.readerScroll.setOnScrollChangeListener { _, _, _, _, _ ->
            persistPosition()
            updateProgress()
            maybeLoadNextWindow()
        }
    }

    override fun onPause() {
        // Whatever the reader was doing, this is the last moment it is certain to
        // get: the position is written now rather than on the debounce.
        positionSaver.removeCallbacksAndMessages(null)
        persistPosition(now = true)
        // And deliberately no pause here. A book being read out loud keeps being
        // read when the screen goes to another app or into a pocket: the
        // notification that came up with it is how it is stopped, and keeping the
        // page silent the moment it is out of sight is what that notification is
        // for. The engine itself is shut down in onDestroy, so nothing is left
        // speaking with nowhere to go.
        super.onPause()
    }

    override fun onDestroy() {
        Narration.detach(this)
        reader?.shutdown()
        reader = null
        super.onDestroy()
    }

    /**
     * Shows a slice of the work, not the whole thing.
     *
     * Shakespeare's complete works are 5.3 million characters; handing that to one
     * TextView means laying out a hundred thousand paragraphs before the first
     * frame, which reads as a hang. A window of 240k characters is about a hundred
     * pages and renders at once; scrolling to the end brings the next window.
     */
    private fun showWindow(start: Int, highlight: Pair<Int, Int>? = null) {
        val from = start.coerceIn(0, (body.length - 1).coerceAtLeast(0))
        val to = (from + WINDOW).coerceAtMost(body.length)
        windowStart = from
        windowEnd = to
        // A new window is a new slice: the heading and highlight spans live in it.
        page = android.text.SpannableString(body.substring(windowStart, windowEnd))
        highlightSpan = null
        highlightLocal = null
        // EDITABLE on purpose: the TextView's copy is then a SpannableStringBuilder,
        // which the per-sentence highlight can mutate in place. The default NORMAL
        // buffer copies my SpannableString into an immutable SpannedString and
        // freezes every later span operation out of the screen.
        binding.readerText.setText(page, android.widget.TextView.BufferType.EDITABLE)
        renderWindow(highlight)
        binding.readerScroll.scrollTo(0, 0)
        updateProgress()
        binding.readerStatus.text = if (to < body.length) {
            getString(R.string.reader_window, from + 1, to, body.length)
        } else {
            getString(R.string.reader_window_end, from + 1, body.length)
        }
    }

    /**
     * Draws the current window: heading lines in display type, and one passage
     * picked out when the speech or a long-press asked for it. Offsets in and out
     * of here are absolute positions in [body]; only the slice is window-relative.
     *
     * The slice is rebuilt only when the window moves. A highlight is mutated in
     * place on the same Spannable - rebuilding a 240-thousand-character slice for
     * every spoken sentence measurably janked the frame for 1.7 s each time, and
     * reading aloud was a slideshow under it. Background spans do not move
     * positions, so a redraw suffices; no relayout happens.
     */
    private fun renderWindow(highlight: Pair<Int, Int>? = null) {
        val slice = page
        for (range in headingRanges) {
            val s = (maxOf(range.first, windowStart) - windowStart)
                .coerceIn(0, slice.length)
            val e = (minOf(range.last + 1, windowEnd) - windowStart)
                .coerceIn(0, slice.length)
            if (e > s) {
                slice.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                    s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                slice.setSpan(android.text.style.RelativeSizeSpan(1.14f),
                    s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        if (highlight != null) {
            val s = (maxOf(highlight.first, windowStart) - windowStart).coerceIn(0, slice.length)
            val e = (minOf(highlight.second, windowEnd) - windowStart).coerceIn(0, slice.length)
            if (e > s) {
                clearHighlightSpan()
                slice.setSpan(android.text.style.BackgroundColorSpan(getColor(R.color.cu_selection)).also {
                    highlightSpan = it
                }, s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        } else {
            clearHighlightSpan()
        }
    }

    /**
     * The per-sentence fast path: the spoken chunk moved within the page, so
     * only the highlight span moves with it.
     *
     * The mutations land on the TextView's own buffer - `textIsSelectable`
     * makes TextView copy the CharSequence into an Editable at set time, so
     * mutating our [page] mirror reaches nothing the screen can see. The text,
     * its layout and every other span are untouched, and the repaint covers
     * just the rows the highlight left and entered.
     */
    private fun refreshHighlightInPlace(from: Int, to: Int) {
        // The live buffer is the TextView's own Editable copy of the page; the
        // highlight mutations reach the screen only through it, never through
        // the page mirror.
        val live = binding.readerText.text as? android.text.Spannable ?: return
        val layout = binding.readerText.layout ?: return
        val len = live.length.coerceAtMost(page.length)
        val oldFirst = highlightLocal?.first?.coerceIn(0, (len - 1).coerceAtLeast(0))
        val oldLast = highlightLocal?.second?.coerceIn(0, (len - 1).coerceAtLeast(0))
        clearHighlightSpan()
        val s = (maxOf(from, windowStart) - windowStart).coerceIn(0, len)
        val e = (minOf(to, windowEnd) - windowStart).coerceIn(0, len)
        var newStart = -1
        var newEnd = -1
        if (e > s) {
            val span = android.text.style.BackgroundColorSpan(getColor(R.color.cu_selection))
            live.setSpan(span, s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            highlightSpan = span
            highlightLocal = s to e
            newStart = s
            newEnd = e
        }
        // One dirty rect over the union of the old rows and the new rows.
        var top = -1
        var bottom = -1
        val oldRange: Pair<Int, Int>? =
            if (oldFirst != null && oldLast != null && oldLast > oldFirst) oldFirst to oldLast else null
        val newRange: Pair<Int, Int>? =
            if (newStart >= 0 && newEnd > newStart) newStart to newEnd else null
        for (range in listOfNotNull(oldRange, newRange)) {
            val first = layout.getLineForOffset(range.first)
            val last = layout.getLineForOffset((range.second - 1).coerceIn(0, len - 1))
            top = if (top < 0) layout.getLineTop(first) else minOf(top, layout.getLineTop(first))
            bottom = if (bottom < 0) layout.getLineBottom(last)
            else maxOf(bottom, layout.getLineBottom(last))
        }
        if (top >= 0 && bottom > top) {
            com.cycleuser.suishen.util.AppLog.i(
                "reader", "quick-highlight rows $top..$bottom",
            )
            binding.readerText.invalidate(0, top, binding.readerText.width, bottom)
        } else {
            binding.readerText.invalidate()
        }
    }

    private var page: android.text.SpannableString = android.text.SpannableString("")

    /** The one highlight span currently in the live text, so the next chunk can drop it. */
    private var highlightSpan: android.text.style.BackgroundColorSpan? = null

    /** The highlight's window-local offsets, so the repaint can stay row-sized. */
    private var highlightLocal: Pair<Int, Int>? = null

    private fun clearHighlightSpan(live: android.text.Spannable? = null) {
        val buffer = live ?: (binding.readerText.text as? android.text.Spannable)
        if (buffer == null) {
            // No live buffer (view not built yet): only the mirror forgets.
            highlightSpan = null
            highlightLocal = null
            return
        }
        val span = highlightSpan ?: return
        runCatching { buffer.removeSpan(span) }
        highlightSpan = null
        highlightLocal = null
    }

    /** Persisted in preferences: a reader should not have to re-pick a size. */
    private fun readingSize(): Float =
        getSharedPreferences("cycleuser", MODE_PRIVATE).getFloat("reader_text_size", 17f)
            .coerceIn(12f, 28f)

    /**
     * Five papers, and the one that ships default is the theme itself: the
     * reader follows whatever the app follows (the system's dark or light),
     * because that is the only choice that needs no setting at all.
     *
     * 0 follow the system, 1 warm paper, 2 high-contrast white,
     * 3 dark, 4 pure black for OLED screens at night.
     *
     * An older install that stored the old numbers keeps its meaning: the old
     * dark (2) becomes the new dark (3).
     */
    private fun applyPaper() {
        var theme = getSharedPreferences("cycleuser", MODE_PRIVATE).getInt("reader_theme", 0)
        if (theme == 2 && !prefMigrated) {
            // Old dark paper (2) now lives at 3; migrate once.
            getSharedPreferences("cycleuser", MODE_PRIVATE).edit().putInt("reader_theme", 3).apply()
            theme = 3
            prefMigrated = true
        }
        val surface = com.google.android.material.color.MaterialColors.getColor(
            binding.readerText, com.google.android.material.R.attr.colorSurface)
        val ink = com.google.android.material.color.MaterialColors.getColor(
            binding.readerText, com.google.android.material.R.attr.colorOnSurface)
        val (bg, fg) = when (theme) {
            1 -> 0xFFF3E8D3.toInt() to 0xFF2B2317.toInt()
            2 -> 0xFFFFFFFF.toInt() to 0xFF000000.toInt()
            3 -> 0xFF15171C.toInt() to 0xFFC6CBD3.toInt()
            4 -> 0xFF000000.toInt() to 0xFFC9C9C9.toInt()
            else -> surface to ink
        }
        val muted = (fg and 0x00FFFFFF) or (0x99 shl 24)
        binding.root.setBackgroundColor(bg)
        binding.readerToolbar.setBackgroundColor(bg)
        binding.readerToolbar.setTitleTextColor(fg)
        binding.readerToolbar.setSubtitleTextColor(muted)
        binding.readerScroll.setBackgroundColor(bg)
        binding.readerText.setTextColor(fg)
        binding.readerStatus.setTextColor(muted)
        // The paper changes; the system-bar icons must follow it or the warm paper
        // gets dark icons on a light strip and the dark paper invisible ones.
        val controller = androidx.core.view.WindowInsetsControllerCompat(window, binding.root)
        when (theme) {
            1, 2 -> controller.isAppearanceLightStatusBars = true
            3, 4 -> {
                controller.isAppearanceLightStatusBars = false
                controller.isAppearanceLightNavigationBars = false
            }
            else -> {
                controller.isAppearanceLightStatusBars = resources.configuration.uiMode and
                    android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                    android.content.res.Configuration.UI_MODE_NIGHT_NO
                controller.isAppearanceLightNavigationBars = controller.isAppearanceLightStatusBars
            }
        }
    }

    /** The one-time reader-theme migration ran inside this process. */
    private var prefMigrated = false

    private fun pickPaper() {
        val prefs = getSharedPreferences("cycleuser", MODE_PRIVATE)
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.reader_theme)
            .setSingleChoiceItems(
                R.array.reader_themes,
                prefs.getInt("reader_theme", 0),
            ) { dialog, which ->
                prefs.edit().putInt("reader_theme", which).apply()
                applyPaper()
                dialog.dismiss()
            }
            .show()
    }

    private fun setTextSize(size: Float) {
        val clamped = size.coerceIn(12f, 28f)
        getSharedPreferences("cycleuser", MODE_PRIVATE).edit()
            .putFloat("reader_text_size", clamped).apply()
        binding.readerText.textSize = clamped
    }

    /** The thin bar under the text: how far into the work this screen is. */
    private fun updateProgress() {
        val child = binding.readerScroll.getChildAt(0) ?: return
        val span = (child.height - binding.readerScroll.height).coerceAtLeast(1)
        val fraction = binding.readerScroll.scrollY.toFloat() / span
        val overall = (windowStart + (windowEnd - windowStart) * fraction) / body.length.coerceAtLeast(1)
        binding.readerProgress.setProgressCompat((overall * 1000).toInt().coerceIn(0, 1000), true)
        binding.readerPercent.text =
            String.format(java.util.Locale.getDefault(), "%.1f%%", overall * 100f)
    }

    /** Play or pause the spoken version, starting from what is on screen. */
    private fun toggleSpeech() {
        val r = reader
        com.cycleuser.suishen.util.AppLog.i("reader", "toggleSpeech reader=${r != null} speaking=${r?.isSpeaking}")
        if (r == null) return
        if (r.isSpeaking) {
            r.pause()
            reflectPlayState(playing = false)
            return
        }
        setJustified(false)
        openNarration()
        r.prepare(this) { ok, timedOut ->
            com.cycleuser.suishen.util.AppLog.i("reader", "tts ready=$ok timedOut=$timedOut")
            if (!ok) {
                val message =
                    if (timedOut) R.string.reader_tts_stuck else R.string.reader_no_tts
                android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
                narrationOpen = false
                Narration.detach(this)
                setJustified(true)
                return@prepare
            }
            spokenIndex = chunkAt(visibleOffset())
            r.start(spokenIndex)
            reflectPlayState(playing = true)
            showPill("")
        }
    }

    private val WINDOW = 240_000

    /** The chunk that contains this absolute offset, in the cached split. */
    private fun chunkAt(offset: Int): Int = reader?.chunkAt(offset) ?: 0

    /** Character offset at the top of the visible area. */
    private fun visibleOffset(): Int {
        val layout = binding.readerText.layout ?: return 0
        val line = layout.getLineForVertical(binding.readerScroll.scrollY)
        return layout.getLineStart(line)
    }

    /** Highlight the spoken chunk and keep it on screen. */
    private fun onChunk(index: Int) {
        runOnUiThread {
            val chunk = reader?.chunk(index) ?: return@runOnUiThread
            spokenIndex = index
            Narration.update()
            highlightFrom = chunk.start
            highlightTo = chunk.end
            highlight(chunk.start, chunk.end)
            binding.readerText.post {
                val layout = binding.readerText.layout ?: return@post
                // The layout only knows the window, so the chunk's absolute offset
                // has to be brought back into it before asking for a line.
                val local = (chunk.start - windowStart)
                    .coerceIn(0, (windowEnd - windowStart - 1).coerceAtLeast(0))
                val line = layout.getLineForOffset(local)
                binding.readerScroll.smoothScrollTo(0, layout.getLineTop(line))
            }
        }
    }

    private fun clearHighlight() {
        highlightFrom = 0
        highlightTo = 0
        clearHighlightSpan()
        binding.readerText.invalidate()
    }

    /** At the bottom of the window, continue with the next slice. */
    private fun maybeLoadNextWindow() {
        if (windowEnd >= body.length) return
        val child = binding.readerScroll.getChildAt(0) ?: return
        val remaining = child.height - (binding.readerScroll.scrollY + binding.readerScroll.height)
        if (remaining < 600) {
            val next = windowEnd
            showWindow(next)
            Notes.saveProgress(this, work?.id ?: return, next)
        }
    }

    /** The beat after the finger stops, when the position actually gets written. */
    private val positionSaver = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * Remember where in the book the reader is.
     *
     * This used to write to SQLite, synchronously, on every scroll event: moving
     * through a book stuttered for the sake of a number nobody looks at until the
     * book closes. The position is now kept in memory while the finger moves and
     * written a beat after it stops. Leaving the screen writes immediately, so a
     * place is never lost.
     */
    private fun persistPosition(now: Boolean = false) {
        val w = work ?: return
        val y = binding.readerScroll.scrollY
        val layout = binding.readerText.layout ?: return
        val line = layout.getLineForVertical(y)
        val offset = (windowStart + layout.getLineStart(line)).coerceAtMost(body.length)
        if (offset == savedOffset) return
        savedOffset = offset
        val id = w.id
        positionSaver.removeCallbacksAndMessages(null)
        if (now) {
            lifecycleScope.launch(Dispatchers.IO) {
                Notes.saveProgress(this@ReaderActivity, id, offset)
            }
        } else {
            positionSaver.postDelayed({
                lifecycleScope.launch(Dispatchers.IO) {
                    Notes.saveProgress(this@ReaderActivity, id, savedOffset)
                }
            }, 800)
        }
    }

    /**
     * Long-press picks a sentence and offers four things to do with it.
     *
     * The platform's own text selection is deliberately not used: on this Android
     * build a long-press inside a selectable TextView crashes in
     * `Editor.startDragAndDrop` ("drag shadow dimensions must be positive"), and a
     * reader that dies when you touch a paragraph is worse than no selection at
     * all. Picking a whole sentence is also the right unit for literature - a word
     * is too small to ask about, a page is too much.
     */
    /**
     * Selection, like every other app's.
     *
     * The platform selection was once considered poisoned here: a long-press
     * crashed in `Editor.startDragAndDrop` ("drag shadow dimensions must be
     * positive") on the Android build this was written on. On this phone it no
     * longer does, so the reader gets real free selection back, with four of
     * ours in the floating toolbar alongside the platform's own copy and
     * share: read it aloud, keep a note, send it to the chat, ask the model.
     * The old whole-sentence long-press is gone - the selection is the word.
     */
    private fun installSelectionActions() {
        binding.readerText.customSelectionActionModeCallback =
            object : ActionMode.Callback2() {
                override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                    menu.add(Menu.NONE, MENU_READ, Menu.NONE, R.string.reader_read_aloud)
                    menu.add(Menu.NONE, MENU_NOTE, Menu.NONE, R.string.reader_keep_note)
                    menu.add(Menu.NONE, MENU_CHAT, Menu.NONE, R.string.reader_send_to_chat)
                    menu.add(Menu.NONE, MENU_ASK, Menu.NONE, R.string.reader_ask_model)
                    com.cycleuser.suishen.util.AppLog.i(
                        "reader", "selection toolbar + ${menu.size()} items",
                    )
                    return true
                }

                override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

                override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                    val span = binding.readerText.text as? Spannable ?: return false
                    val from = binding.readerText.selectionStart.coerceIn(0, span.length)
                    val to = binding.readerText.selectionEnd.coerceIn(0, span.length)
                    if (to <= from) return false
                    val absolute = windowStart + from
                    when (item.itemId) {
                        MENU_READ -> {
                            lastSelectionStart = absolute
                            selectedQuote = quoteOf(absolute, windowStart + binding.readerText.selectionEnd)
                            readFromSelection()
                        }
                        MENU_NOTE -> keepNote(quoteOf(absolute, (windowStart + to)))
                        MENU_CHAT -> handSelectionToChat(from, to, send = true)
                        MENU_ASK -> handSelectionToChat(from, to, send = false)
                        else -> return false
                    }
                    mode.finish()
                    return true
                }

                override fun onDestroyActionMode(mode: ActionMode) = Unit
            }
        // A tap is a needle: reading starts (or jumps) from the line under the
        // finger, which is how "start from somewhere" works without any menu at
        // all. A tap that begins a selection is still a long-press away.
        binding.readerText.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downTime = event.eventTime
                }
                android.view.MotionEvent.ACTION_UP -> {
                    val moved = (event.x - downX) * (event.x - downX) +
                        (event.y - downY) * (event.y - downY)
                    val quick = (event.eventTime - downTime) < TAP_MS
                    if (quick && moved < TAP_SLOP_SQ) {
                        v.post { tapNeedle(event.x, event.y) }
                    }
                }
            }
            false
        }
        binding.readerText.setOnLongClickListener(null)
    }

    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L

    private fun tapNeedle(x: Float, y: Float) {
        val layout = binding.readerText.layout ?: return
        val line = layout.getLineForVertical(y.toInt())
        val at = windowStart + layout.getOffsetForHorizontal(line, x)
        lastSelectionStart = at.coerceIn(0, body.length)
        if (reader?.isSpeaking == true) {
            // A tap while the speaker is on moves the needle: it keeps reading,
            // from the sentence under the finger.
            reader?.pause()
        }
        readFromSelection()
        com.cycleuser.suishen.util.AppLog.i("reader", "tap needle at=$lastSelectionStart")
    }

    /** The selection's text in absolute body coordinates (a window-local span). */
    private fun quoteOf(from: Int, to: Int): String {
        val start = from.coerceIn(0, body.length)
        val end = to.coerceIn(0, body.length)
        return if (end <= start) "" else body.substring(start, end).trim()
    }

    /** Selection → chat: prefilled question, or the text sent as its own turn. */
    private fun handSelectionToChat(windowFrom: Int, windowTo: Int, send: Boolean) {
        val start = (windowStart + windowFrom).coerceIn(0, body.length)
        val end = (windowStart + windowTo).coerceIn(0, body.length)
        val text = quoteOf(start, end)
        if (text.isBlank()) return
        handToChat(text, send)
    }

    /** The sentence that contains [offset], bounded by newlines and end punctuation. */
    private fun sentenceAround(body: String, offset: Int): Pair<Int, Int> {
        if (body.isEmpty()) return 0 to 0
        val at = offset.coerceIn(0, body.length - 1)
        val stops = charArrayOf('。', '！', '？', '.', '!', '?', '\n', '；', ';')
        var start = at
        while (start > 0 && body[start - 1] !in stops) start--
        var end = at
        while (end < body.length && body[end] !in stops) end++
        if (end < body.length) end++
        // Trim a runaway sentence down to something a dialog can show.
        if (end - start > 400) {
            start = (at - 200).coerceAtLeast(start)
            end = (start + 400).coerceAtMost(end)
        }
        return start to end
    }

    /**
     * Highlights one passage, given as offsets into the whole work. If the passage
     * is not in the window on screen, the window moves to it - which is what makes
     * reading aloud work in a book too big to hold in one TextView.
     */
    private fun highlight(from: Int, to: Int) {
        com.cycleuser.suishen.util.AppLog.i(
            "reader", "highlight from=$from of ${body.length} window=$windowStart..$windowEnd",
        )
        highlightFrom = from
        highlightTo = to
        if (from < windowStart || from >= windowEnd) {
            showWindow(from, from to to)
        } else {
            refreshHighlightInPlace(from, to)
        }
    }

    /**
     * The selection pill.
     *
     * A long-press raises a floating bar over the page - the media-player way -
     * instead of parking the text behind a five-item menu. Read aloud is the
     * first tap; note, send and rate sit beside it; ask-the-model and copy, the
     * two calm extras, live under "more". The bar drops itself when the reading
     * finishes or the user picks a different sentence.
     */
    private fun showPill(quote: String) {
        if (quote.isNotBlank()) {
            selectedQuote = quote
        } else if (selectedQuote.isBlank()) {
            // A tap-needle has no quote of its own; the "more" actions quote the
            // sentence around the needle.
            val (startAt, endAt) = sentenceAround(body, lastSelectionStart)
            selectedQuote = body.substring(startAt, endAt).trim()
        }
        binding.pillRead.setImageResource(R.drawable.ic_speaker)
        binding.selectionPill.isVisible = true
    }

    private fun hidePill() {
        binding.selectionPill.isVisible = false
    }

    /** One rate step; taps cycle 0.9 → 1.0 → 1.1 → 1.25 → 1.5 → back. */
    private val rates = floatArrayOf(0.9f, 1.0f, 1.1f, 1.25f, 1.5f)

    private var rateIndex = 1

    private fun cycleRate(): Float {
        rateIndex = (rateIndex + 1) % rates.size
        return rates[rateIndex]
    }

    private fun rateLabel(value: Float): String {
        val one = value * 10f
        return if (one == one.toInt().toFloat()) {
            String.format(java.util.Locale.US, "%.1f×", value)
        } else {
            String.format(java.util.Locale.US, "%.2f×", value)
        }
    }

    /**
     * Justified text costs a full re-judge of every line whenever anything in
     * the paragraph's spans changes, and per spoken chunk that was a ~1.7 s
     * frame - reading aloud was a slideshow under its own highlight. While the
     * speaker is on, the lines are left-aligned; the switch back happens once,
     * on purpose, when the speech is paused or done.
     */
    private fun setJustified(enabled: Boolean) {
        val mode = if (enabled) android.text.Layout.JUSTIFICATION_MODE_INTER_WORD
        else android.text.Layout.JUSTIFICATION_MODE_NONE
        if (binding.readerText.justificationMode == mode) return
        // Setting the mode re-measures the text once; the spans in [page]
        // survive, so the highlight keeps its place.
        binding.readerText.justificationMode = mode
    }

    /**
     * Say out loud - on the pill, in the toolbar and in the notification - whether
     * the book is speaking.
     *
     * The three of them used to be updated one at a time at each call site, and a
     * call site that forgot one left a play arrow on a page that was reading, or
     * a pause on a silent one. There is one place to get it right now.
     */
    private fun reflectPlayState(playing: Boolean) {
        binding.pillRead.apply {
            setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_speaker)
            contentDescription = getString(
                if (playing) R.string.reader_pill_pause else R.string.reader_read_aloud,
            )
            isEnabled = true
            alpha = 1f
        }
        binding.readerToolbar.menu.findItem(R.id.action_reader_play)
            ?.setIcon(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        // Justified text is what made a spoken chunk cost a whole second to draw,
        // so the page is left-aligned for as long as the speaker is on.
        setJustified(!playing)
        Narration.update()
    }

    /**
     * Bring up the transport: the notification with its buttons, and the media
     * session a headset and the lock screen press through.
     *
     * Started here rather than at the first word, because a book that is binding
     * to a cold voice engine is already a reading in progress, and the pill shows
     * it greyed and waiting.
     */
    private fun openNarration() {
        narrationOpen = true
        Narration.attach(narrationControl)
        runCatching { NarrationService.start(this) }
            .onFailure { com.cycleuser.suishen.util.AppLog.w("reader", "no notification: ${it.message}") }
    }

    /** Reads from the selected sentence in book order.
     *
     * Speaking the quote as an island desynchronises the character indexes from
     * the body and scrolls the window to the start; the selection is only where
     * the needle is dropped, the book is what is read.
     */
    private fun readFromSelection() {
        reader?.let { r ->
            if (r.isSpeaking) {
                r.pause()
                reflectPlayState(playing = false)
                return
            }
            // Binding to the voice engine can take tens of seconds on a cold
            // engine; a greyed read button says the tap was received. The
            // unjustified switch happens here too: by the time the voice starts,
            // the once-only re-layout is long over.
            setJustified(false)
            showPill("")
            openNarration()
            binding.pillRead.apply {
                isEnabled = false
                alpha = 0.4f
            }
            r.prepare(this) { ok, timedOut ->
                if (ok) {
                    spokenIndex = chunkAt(lastSelectionStart)
                    r.start(spokenIndex)
                    reflectPlayState(playing = true)
                } else {
                    val message =
                        if (timedOut) R.string.reader_tts_stuck else R.string.reader_no_tts
                    android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
                    // Nothing is being read, so nothing belongs in the tray.
                    narrationOpen = false
                    Narration.detach(this)
                    reflectPlayState(playing = false)
                }
            }
        }
    }

    private fun installPill() {
        binding.pillRead.setOnClickListener { readFromSelection() }
        binding.pillNote.setOnClickListener { keepNote(selectedQuote) }
        binding.pillSend.setOnClickListener { handToChat(selectedQuote, send = true) }
        binding.pillRate.setOnClickListener {
            val value = cycleRate()
            reader?.setRate(value)
            binding.pillRate.text = rateLabel(value)
        }
        binding.pillMore.setOnClickListener { showPillMore() }
        binding.pillClose.setOnClickListener { hidePill() }
    }

    /** Ask the model about the passage, or copy it - the quiet extras. */
    private fun showPillMore() {
        MaterialAlertDialogBuilder(this)
            .setTitle(selectedQuote.take(120))
            .setItems(
                arrayOf(
                    getString(R.string.reader_ask_model),
                    getString(android.R.string.copy),
                ),
            ) { dialog, which ->
                when (which) {
                    0 -> handToChat(selectedQuote, send = false)
                    1 -> {
                        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        clipboard.setPrimaryClip(
                            android.content.ClipData.newPlainText("text", selectedQuote),
                        )
                        android.widget.Toast.makeText(
                            this, R.string.reader_copied, android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
                dialog.dismiss()
            }
            .show()
    }

    /** Quote plus whatever the user types, stored against the work. */
    private fun keepNote(quote: String) {
        val w = work ?: return
        val field = EditText(this).apply {
            hint = getString(R.string.reader_note_hint)
            setPadding(48, 24, 48, 24)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.reader_keep_note)
            .setView(field)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.reader_note_save) { _, _ ->
                lifecycleScope.launch {
                    val note = field.text?.toString().orEmpty()
                    withContext(Dispatchers.IO) {
                        Notes.add(this@ReaderActivity, w, quote, note)
                    }
                    // The save is quiet otherwise: nothing says it landed.
                    runCatching {
                        android.widget.Toast.makeText(
                            this@ReaderActivity, R.string.reader_note_saved,
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
            .show()
    }

    /** Quote sent to the chat: prefilled for editing, or fired off straight away. */
    private fun handToChat(quote: String, send: Boolean) {
        val w = work ?: return
        val intent = Intent(this, MainActivity::class.java).apply {
            if (send) {
                putExtra(MainActivity.EXTRA_ASK, quote)
            } else {
                val prompt = getString(R.string.reader_ask_template, w.label(), quote.take(600))
                putExtra(MainActivity.EXTRA_PREFILL, prompt)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        startActivity(intent)
    }
}
