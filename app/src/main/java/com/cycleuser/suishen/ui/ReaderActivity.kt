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

    /**
     * A stored work marks its headings with markdown ("## Part I Writing"). That
     * is structure, not prose: the marker is stripped before anything measures
     * offsets - the speech chunks, the reading position and the sentence picker
     * all count characters in [body] - and the range is kept so the line can be
     * set in display type.
     */
    private val headingRanges = mutableListOf<IntRange>()

    /** Fills [body] with the stored text minus its heading markers. */
    private fun install(text: String) {
        val out = StringBuilder(text.length)
        headingRanges.clear()
        val lines = text.split("\n")
        for ((index, line) in lines.withIndex()) {
            val marker = HEADING_MARK.find(line)
            if (marker != null) {
                val start = out.length
                out.append(line.removeRange(marker.range))
                if (out.length > start) headingRanges.add(start until out.length)
            } else {
                out.append(line)
            }
            if (index != lines.lastIndex) out.append('\n')
        }
        body = out.toString()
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
            val pair = withContext(Dispatchers.IO) { Library.text(this@ReaderActivity, id) }
            if (pair == null) {
                binding.readerStatus.text = getString(R.string.reader_missing)
                return@launch
            }
            val (w, text) = pair
            work = w
            install(text)
            binding.readerToolbar.title = w.label()
            binding.readerStatus.text = getString(R.string.reader_status, w.book, body.length)
            savedOffset = withContext(Dispatchers.IO) { Notes.progress(this@ReaderActivity, w.id) }
                .coerceIn(0, (body.length - 1).coerceAtLeast(0))
            // Where it was left, not where it starts: the window begins at the saved
            // offset, so the line that was on screen when the book closed is the
            // first line when it opens again.
            showWindow(savedOffset)
            reader = ReaderTts(
                context = this@ReaderActivity,
                onChunk = { index -> onChunk(index) },
                onFinished = {
                    runOnUiThread {
                        binding.readerToolbar.menu.findItem(R.id.action_reader_play)
                            ?.setIcon(R.drawable.ic_play)
                        binding.pillRead.apply {
                            setImageResource(R.drawable.ic_speaker)
                            contentDescription = getString(R.string.reader_read_aloud)
                        }
                        clearHighlight()
                        setJustified(true)
                    }
                },
            ).also { it.setText(body) }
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
        persistPosition()
        reader?.pause()
        super.onPause()
    }

    override fun onDestroy() {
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
                slice.setSpan(android.text.style.BackgroundColorSpan(0x33FFC107).also {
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
            val span = android.text.style.BackgroundColorSpan(0x33FFC107)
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
     * Three papers to read on: the app theme, warm paper, and a dark one for the
     * lights-out reading that exam prep actually happens in. Persisted, because
     * re-picking it every time a book opens is not a choice anyone should make.
     */
    private fun applyPaper() {
        val theme = getSharedPreferences("cycleuser", MODE_PRIVATE).getInt("reader_theme", 0)
        val surface = com.google.android.material.color.MaterialColors.getColor(
            binding.readerText, com.google.android.material.R.attr.colorSurface)
        val ink = com.google.android.material.color.MaterialColors.getColor(
            binding.readerText, com.google.android.material.R.attr.colorOnSurface)
        val (bg, fg) = when (theme) {
            1 -> 0xFFF3E8D3.toInt() to 0xFF2B2317.toInt()
            2 -> 0xFF15171C.toInt() to 0xFFC6CBD3.toInt()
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
            1 -> {
                controller.isAppearanceLightStatusBars = true
                controller.isAppearanceLightNavigationBars = true
            }
            2 -> {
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
        val item = binding.readerToolbar.menu.findItem(R.id.action_reader_play)
        if (r.isSpeaking) {
            r.pause()
            item?.setIcon(R.drawable.ic_play)
            setJustified(true)
            return
        }
        setJustified(false)
        r.prepare(this) { ok, timedOut ->
            com.cycleuser.suishen.util.AppLog.i("reader", "tts ready=$ok timedOut=$timedOut")
            if (!ok) {
                val message =
                    if (timedOut) R.string.reader_tts_stuck else R.string.reader_no_tts
                android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
                setJustified(true)
                return@prepare
            }
            val from = chunkAt(visibleOffset())
            r.start(from)
            item?.setIcon(R.drawable.ic_pause)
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

    private fun persistPosition() {
        val w = work ?: return
        val y = binding.readerScroll.scrollY
        val layout = binding.readerText.layout ?: return
        val line = layout.getLineForVertical(y)
        val offset = (windowStart + layout.getLineStart(line)).coerceAtMost(body.length)
        if (offset != savedOffset) {
            savedOffset = offset
            Notes.saveProgress(this, w.id, offset)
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
    private fun installSelectionActions() {
        var downX = 0f
        var downY = 0f
        binding.readerText.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                }
                android.view.MotionEvent.ACTION_UP -> {
                    // A long press is a down and an up at almost the same place; the
                    // handler below also fires, and the span is cleared here.
                }
            }
            false
        }
        binding.readerText.setOnLongClickListener { v ->
            val textView = v as android.widget.TextView
            val layout = textView.layout ?: return@setOnLongClickListener false
            val line = layout.getLineForVertical(downY.toInt())
            val offset = layout.getOffsetForHorizontal(line, downX)
                .coerceIn(0, textView.text.length)
            // The TextView holds a window, not the book: the touch is an offset
            // into the slice and everything else counts the whole work.
            val at = (windowStart + offset).coerceIn(0, body.length)
            val (startAt, endAt) = sentenceAround(body, at)
            if (endAt <= startAt) return@setOnLongClickListener false
            val quote = body.substring(startAt, endAt).trim()
            if (quote.isBlank()) return@setOnLongClickListener true
            lastSelectionStart = startAt
            highlight(startAt, endAt)
            // Selection first, menu never: the pill comes up over the text and
            // reading aloud is one tap from it.
            showPill(quote)
            // A selection during a live reading moves the needle, not the state:
            // it keeps playing, from the new sentence.
            val r = reader
            if (r != null && r.isSpeaking) {
                r.pause()
                readFromSelection()
            }
            true
        }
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
        selectedQuote = quote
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
                binding.pillRead.apply {
                    setImageResource(R.drawable.ic_speaker)
                    contentDescription = getString(R.string.reader_read_aloud)
                    isEnabled = true
                    alpha = 1f
                }
                binding.readerToolbar.menu.findItem(R.id.action_reader_play)
                    ?.setIcon(R.drawable.ic_play)
                setJustified(true)
                return
            }
            // Binding to the voice engine can take tens of seconds on a cold
            // engine; a greyed read button says the tap was received. The
            // unjustified switch happens here too: by the time the voice starts,
            // the once-only re-layout is long over.
            setJustified(false)
            binding.pillRead.apply {
                isEnabled = false
                alpha = 0.4f
            }
            r.prepare(this) { ok, timedOut ->
                if (ok) {
                    r.start(chunkAt(lastSelectionStart))
                    binding.pillRead.apply {
                        setImageResource(R.drawable.ic_pause)
                        contentDescription = getString(R.string.reader_pill_pause)
                        isEnabled = true
                        alpha = 1f
                    }
                    binding.readerToolbar.menu.findItem(R.id.action_reader_play)
                        ?.setIcon(R.drawable.ic_pause)
                } else {
                    val message =
                        if (timedOut) R.string.reader_tts_stuck else R.string.reader_no_tts
                    android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
                    binding.pillRead.apply {
                        setImageResource(R.drawable.ic_speaker)
                        contentDescription = getString(R.string.reader_read_aloud)
                        isEnabled = true
                        alpha = 1f
                    }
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
