package com.cycleuser.suishen.ui

import android.content.Intent
import android.os.Bundle
import android.text.Spannable
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.widget.EditText
import androidx.appcompat.app.AppCompatActivity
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
                        clearHighlight()
                    }
                },
            ).also { it.setText(body) }
        }

        installSelectionActions()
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
     */
    private fun renderWindow(highlight: Pair<Int, Int>? = null) {
        val slice = android.text.SpannableString(body.substring(windowStart, windowEnd))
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
                slice.setSpan(android.text.style.BackgroundColorSpan(0x33FFC107),
                    s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        binding.readerText.text = slice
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
            return
        }
        r.prepare(this) { ok ->
            com.cycleuser.suishen.util.AppLog.i("reader", "tts ready=$ok")
            if (!ok) {
                android.widget.Toast.makeText(this, R.string.reader_no_tts, android.widget.Toast.LENGTH_SHORT).show()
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
        renderWindow()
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
            showActions(quote)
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
        highlightFrom = from
        highlightTo = to
        if (from < windowStart || from >= windowEnd) {
            showWindow(from, from to to)
        } else {
            renderWindow(from to to)
        }
    }

    private fun showActions(quote: String) {
        val options = arrayOf(
            getString(R.string.reader_ask_model),
            getString(R.string.reader_keep_note),
            getString(R.string.reader_read_aloud),
            getString(R.string.reader_send_to_chat),
            getString(android.R.string.copy),
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(quote.take(120))
            .setItems(options) { _, which ->
                when (which) {
                    // Ask: the question template goes into the chat box for editing.
                    0 -> handToChat(quote, send = false)
                    1 -> keepNote(quote)
                    // Read aloud from the selection in book order, not from the quote
                    // alone - speaking an island of text desynchronises the highlight
                    // from the body and scrolls the window away to the start.
                    2 -> reader?.let { r ->
                        r.prepare(this) { ok ->
                            if (ok) {
                                r.start(chunkAt(lastSelectionStart))
                                binding.readerToolbar.menu.findItem(R.id.action_reader_play)
                                    ?.setIcon(R.drawable.ic_pause)
                            } else {
                                android.widget.Toast.makeText(
                                    this, R.string.reader_no_tts, android.widget.Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    }
                    // Send: the passage goes to the chat and is answered as-is.
                    3 -> handToChat(quote, send = true)
                    else -> {
                        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("text", quote))
                        android.widget.Toast.makeText(this, R.string.reader_copied, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setOnDismissListener {
                // Back to the slice on screen - this used to set the whole book
                // (millions of characters) into the one TextView on every dismiss.
                renderWindow(if (reader?.isSpeaking == true) highlightFrom to highlightTo else null)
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
