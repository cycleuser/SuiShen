package com.cycleuser.suishen.library

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.cycleuser.suishen.util.AppLog
import java.io.File

/**
 * The literature shelf: two ZIM archives, extracted to one SQLite file.
 *
 * The extraction happens on a desktop (`scripts/build_library.py`), because ZIM
 * clusters are zstd or xz and shipping a decompressor for both into the APK buys
 * nothing: the corpus does not change while the phone is in a pocket. What runs on
 * the phone is the part that matters - the index lookup, the reading, and the model
 * that talks about what it read.
 *
 * Shape of the data: one row per work, plain text. The tools then have two cheap
 * moves: find a work by title, author, year or source, and read a slice of it.
 * Searching *inside* a work happens in one row, which is small enough to scan.
 */
object Library {

    private const val TAG = "library"
    const val DIR = "library"
    const val FILE = "library.db"

    /** One row of the shelf. */
    data class Work(
        val id: Long,
        val book: String,
        val author: String,
        val title: String,
        val lang: String,
        val year: String,
        val chars: Int,
    ) {
        /** "托尔斯泰《战争与和平》". Underscore slugs get real spaces for people; the DB
         *  text is untouched. */
        fun label(): String = buildString {
            if (author.isNotBlank()) append(author).append(' ')
            append('《').append(title.replace('_', ' ')).append('》')
            // "2013年12月大学英语六级真题" already says which year it is.
            if (year.isNotBlank() && !title.contains(year)) append(" (").append(year).append(')')
        }
    }

    private var db: SQLiteDatabase? = null
    private var openedPath: String? = null

    fun file(context: Context): File = File(File(context.filesDir, DIR), FILE)

    fun available(context: Context): Boolean = file(context).isFile

    @Synchronized
    private fun open(context: Context): SQLiteDatabase? {
        val target = file(context)
        if (!target.isFile) return null
        val path = target.absolutePath
        val current = db
        if (current != null && current.isOpen && openedPath == path) return current
        runCatching { current?.close() }
        return runCatching {
            SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY).also {
                db = it
                openedPath = path
                AppLog.i(TAG, "opened ${target.length() / 1_000_000} MB shelf")
            }
        }.onFailure { AppLog.e(TAG, "could not open the shelf", it) }.getOrNull()
    }

    /** How many works and from which collections, or null when nothing is installed. */
    fun summary(context: Context): Pair<Int, List<Pair<String, Int>>>? {
        val handle = open(context) ?: return null
        return runCatching {
            var total = 0
            val books = mutableListOf<Pair<String, Int>>()
            handle.rawQuery("SELECT book, COUNT(*) FROM works GROUP BY book", null).use { c ->
                while (c.moveToNext()) {
                    val n = c.getInt(1)
                    total += n
                    books.add(c.getString(0) to n)
                }
            }
            total to books
        }.getOrNull()
    }

    /**
     * Finds works by title, author, year or source.
     *
     * Every term has to match one of those columns, so "托尔斯泰 战争" narrows rather
     * than widens. Metadata only: this is a table of a thousand rows, so it answers
     * in about a millisecond even with LIKE.
     */
    fun search(context: Context, query: String, limit: Int = 8): List<Work> {
        val handle = open(context) ?: return emptyList()
        val terms = query.trim().split(Regex("\\s+")).filter { it.isNotBlank() }.take(4)
        if (terms.isEmpty()) return emptyList()
        val where = StringBuilder()
        val args = mutableListOf<String>()
        for (term in terms) {
            if (where.isNotEmpty()) where.append(" AND ")
            where.append("(title LIKE ? OR author LIKE ? OR year LIKE ? OR book LIKE ?)")
            val like = "%$term%"
            repeat(4) { args.add(like) }
        }
        args.add(limit.coerceIn(1, 30).toString())
        return runCatching {
            val out = mutableListOf<Work>()
            handle.rawQuery(
                "SELECT id, book, author, title, lang, year, chars FROM works " +
                    "WHERE $where ORDER BY chars DESC LIMIT ?",
                args.toTypedArray(),
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        Work(
                            id = c.getLong(0),
                            book = c.getString(1) ?: "",
                            author = c.getString(2) ?: "",
                            title = c.getString(3) ?: "",
                            lang = c.getString(4) ?: "",
                            year = c.getString(5) ?: "",
                            chars = c.getInt(6),
                        )
                    )
                }
            }
            out
        }.getOrElse { emptyList() }
    }

    /**
     * Where the actual text starts.
     *
     * Measured: the first two thousand characters of War and Peace are the table of
     * contents, so "read the opening" handed the model a list of CHAPTER headings
     * and it had nothing to summarise. Trimming by line length alone is not enough,
     * because an exam paper is mostly short lines too - and it opens with a title,
     * "Part I Writing", and then real prose that must not be eaten.
     *
     * So a contents list has to prove itself: a run of at least eight short lines
     * straight from the top, and inside that run either a line that says Contents
     * (in either language) or a crowd of lines ending in a page number. Measured on
     * the shelf as built: 95 of 566 literary works qualify, 8 of 419 Nobel works,
     * and none of the 341 exam papers.
     */
    private fun skipFrontMatter(body: String): Int {
        val lines = body.split("\n")
        val limit = minOf(lines.size, 600)
        var from = 0
        while (from < limit && lines[from].isBlank()) from++
        val marker = Regex("^(contents|table of contents|toc|目次|目录)$", RegexOption.IGNORE_CASE)
        val pageish = Regex("[\\s.·…\\-]*\\d{1,4}\\s*$")
        val run = mutableListOf<String>()
        var end = -1
        for (j in from until limit) {
            // A heading marker is markup, not text: "## Contents" is still the
            // heading that proves the run below it is a table of contents.
            val line = lines[j].trim().replaceFirst(Regex("^#{1,6}\\s*"), "")
            if (line.isEmpty()) continue // blank lines are neutral, not a break
            if (line.length >= 40) {
                end = j
                break
            }
            run.add(line)
        }
        if (end < 0 || run.size < 8) return 0
        val numbered = run.count { it.matches(pageish) }
        val hasMarker = run.any { it.matches(marker) }
        if (!hasMarker && numbered * 10 < run.size * 3) return 0
        var offset = 0
        for (i in 0 until end) offset += lines[i].length + 1
        return if (offset >= body.length - 500) 0 else offset
    }

    /** Reads [chars] characters starting at [start] (1-based, like SQL substr). */
    fun read(context: Context, id: Long, start: Int = 1, chars: Int = 2000): Pair<Work, String>? {
        val handle = open(context) ?: return null
        val effectiveStart = if (start <= 1) {
            // Peek at the top of the work to see whether it opens with a contents list.
            val head = runCatching {
                handle.rawQuery(
                    "SELECT substr(text, 1, 16000) FROM works WHERE id = ?", arrayOf(id.toString()),
                ).use { c -> if (c.moveToNext()) c.getString(0) ?: "" else "" }
            }.getOrDefault("")
            skipFrontMatter(head) + 1
        } else {
            start
        }
        return runCatching {
            handle.rawQuery(
                "SELECT substr(text, ?, ?), book, author, title, lang, year, chars " +
                    "FROM works WHERE id = ?",
                arrayOf(effectiveStart.coerceAtLeast(1).toString(),
                    chars.coerceIn(200, 8000).toString(), id.toString()),
            ).use { c ->
                if (!c.moveToNext()) return null
                val work = Work(id, c.getString(1) ?: "", c.getString(2) ?: "", c.getString(3) ?: "",
                    c.getString(4) ?: "", c.getString(5) ?: "", c.getInt(6))
                work to (c.getString(0) ?: "")
            }
        }.getOrNull()
    }

    /** The whole text of one work, for the reader screen. */
    fun text(context: Context, id: Long): Pair<Work, String>? {
        val handle = open(context) ?: return null
        return runCatching {
            handle.rawQuery(
                "SELECT text, book, author, title, lang, year, chars FROM works WHERE id = ?",
                arrayOf(id.toString()),
            ).use { c ->
                if (!c.moveToNext()) return null
                val work = Work(id, c.getString(1) ?: "", c.getString(2) ?: "", c.getString(3) ?: "",
                    c.getString(4) ?: "", c.getString(5) ?: "", c.getInt(6))
                work to (c.getString(0) ?: "")
            }
        }.getOrNull()
    }

    /**
     * Finds a phrase inside one work, with a little context around each hit.
     *
     * One work is at most a few megabytes, so this is a plain scan rather than an
     * index - and unlike a global index it works for any phrase, including Chinese
     * with no spaces and the punctuation of an old translation.
     */
    fun find(context: Context, id: Long, phrase: String, limit: Int = 5): Pair<Work, List<String>>? {
        val pair = text(context, id) ?: return null
        val (work, body) = pair
        val needle = phrase.trim()
        if (needle.isEmpty()) return work to emptyList()
        val haystack = body.lowercase()
        val query = needle.lowercase()
        val snippets = mutableListOf<String>()
        var from = 0
        while (snippets.size < limit) {
            val at = haystack.indexOf(query, from)
            if (at < 0) break
            val lo = (at - 120).coerceAtLeast(0)
            val hi = (at + query.length + 180).coerceAtMost(body.length)
            snippets.add(
                body.substring(lo, hi).replace(Regex("\\s+"), " ").trim()
            )
            from = at + query.length
        }
        return work to snippets
    }

    /** One work by id, without its text. */
    fun byId(context: Context, id: Long): Work? {
        val handle = open(context) ?: return null
        return runCatching {
            handle.rawQuery(
                "SELECT id, book, author, title, lang, year, chars FROM works WHERE id = ?",
                arrayOf(id.toString()),
            ).use { c ->
                if (!c.moveToNext()) null else Work(
                    c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "",
                    c.getString(3) ?: "", c.getString(4) ?: "", c.getString(5) ?: "",
                    c.getInt(6),
                )
            }
        }.getOrNull()
    }

    /**
     * The last few works actually read, newest first, with how far into them you
     * are.
     *
     * A work opened and closed without moving is left out: "Continue reading" is a
     * promise about where you stopped, and a row that says 0% read is a book you
     * never started, which is what made the row look broken on a phone where most
     * of the recent taps were a glance at an exam paper. Reading further than the
     * first screen of a very long text still counts, so the test is the recorded
     * position rather than the rounded percentage.
     */
    fun continueReading(context: Context, limit: Int = 5): List<Pair<Work, Int>> {
        val out = mutableListOf<Pair<Work, Int>>()
        val recent = com.cycleuser.suishen.library.Notes.recentProgress(context, limit + 4)
        for ((id, offset) in recent) {
            if (offset <= 0) continue
            val work = byId(context, id) ?: continue
            val percent = if (work.chars > 0) (offset * 100 / work.chars).coerceIn(0, 100) else 0
            out.add(work to percent)
            if (out.size == limit) break
        }
        return out
    }

    /** Titles only, for the shelf screen. */
    fun shelf(context: Context, book: String? = null, limit: Int = 400): List<Work> {
        val handle = open(context) ?: return emptyList()
        val out = mutableListOf<Work>()
        runCatching {
            // Ordered by title inside its collection, not by author: a shelf whose
            // author-less overview pages sort first opens on a plot-summary sheet
            // instead of a book, and a title sort is what makes a stack of exam
            // papers come out in year order on its own.
            val sql = if (book == null) {
                "SELECT id, book, author, title, lang, year, chars FROM works " +
                    "ORDER BY book, title LIMIT ?"
            } else {
                "SELECT id, book, author, title, lang, year, chars FROM works " +
                    "WHERE book = ? ORDER BY title LIMIT ?"
            }
            val args = if (book == null) arrayOf(limit.toString()) else arrayOf(book, limit.toString())
            handle.rawQuery(sql, args).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        Work(c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "",
                            c.getString(3) ?: "", c.getString(4) ?: "", c.getString(5) ?: "",
                            c.getInt(6))
                    )
                }
            }
        }
        return out
    }
}
