package com.cycleuser.suishen.library

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.cycleuser.suishen.util.AppLog
import java.io.File

/**
 * Notes and reading positions, kept apart from the shelf.
 *
 * The shelf database is read-only and comes from a desktop build; this file is
 * small, written on the phone, and survives replacing the shelf.
 *
 * A note is a quote plus whatever you wrote about it, addressed to one work. The
 * quote is stored rather than a character offset, because the offset points into
 * a database that can be rebuilt with different text - the words are the thing
 * worth keeping.
 */
object Notes {

    private const val TAG = "notes"
    private const val FILE = "notes.db"

    data class Note(
        val id: Long,
        val workId: Long,
        val title: String,
        val author: String,
        val quote: String,
        val body: String,
        val createdAt: Long,
    )

    private var db: SQLiteDatabase? = null

    private fun open(context: Context): SQLiteDatabase? {
        db?.let { if (it.isOpen) return it }
        return runCatching {
            SQLiteDatabase.openOrCreateDatabase(File(context.filesDir, FILE), null).also {
                it.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS notes (
                      id INTEGER PRIMARY KEY AUTOINCREMENT,
                      work_id INTEGER NOT NULL,
                      title TEXT NOT NULL,
                      author TEXT NOT NULL,
                      quote TEXT NOT NULL,
                      body TEXT NOT NULL,
                      created_at INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                it.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS progress (
                      work_id INTEGER PRIMARY KEY,
                      offset INTEGER NOT NULL,
                      updated_at INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db = it
                AppLog.i(TAG, "notes ready")
            }
        }.onFailure { AppLog.e(TAG, "could not open notes", it) }.getOrNull()
    }

    fun add(
        context: Context,
        work: Library.Work,
        quote: String,
        body: String,
    ): Long? {
        val handle = open(context) ?: return null
        val values = ContentValues().apply {
            put("work_id", work.id)
            put("title", work.title)
            put("author", work.author)
            put("quote", quote.take(2000))
            put("body", body)
            put("created_at", System.currentTimeMillis())
        }
        return runCatching { handle.insert("notes", null, values) }.getOrNull()
    }

    fun all(context: Context): List<Note> {
        val handle = open(context) ?: return emptyList()
        val out = mutableListOf<Note>()
        runCatching {
            handle.rawQuery(
                "SELECT id, work_id, title, author, quote, body, created_at " +
                    "FROM notes ORDER BY created_at DESC",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        Note(
                            c.getLong(0), c.getLong(1), c.getString(2) ?: "", c.getString(3) ?: "",
                            c.getString(4) ?: "", c.getString(5) ?: "", c.getLong(6),
                        )
                    )
                }
            }
        }
        return out
    }

    fun delete(context: Context, id: Long): Boolean {
        val handle = open(context) ?: return false
        return runCatching { handle.delete("notes", "id = ?", arrayOf(id.toString())) > 0 }
            .getOrDefault(false)
    }

    /** Where the reader left off in a work, as a character offset. */
    fun progress(context: Context, workId: Long): Int {
        val handle = open(context) ?: return 0
        return runCatching {
            handle.rawQuery("SELECT offset FROM progress WHERE work_id = ?", arrayOf(workId.toString()))
                .use { c -> if (c.moveToNext()) c.getInt(0) else 0 }
        }.getOrDefault(0)
    }

    /** The works opened most recently, with the offset they were left at. */
    fun recentProgress(context: Context, limit: Int = 5): List<Pair<Long, Int>> {
        val handle = open(context) ?: return emptyList()
        val out = mutableListOf<Pair<Long, Int>>()
        runCatching {
            handle.rawQuery(
                "SELECT work_id, offset FROM progress ORDER BY updated_at DESC LIMIT ?",
                arrayOf(limit.toString()),
            ).use { c ->
                while (c.moveToNext()) out.add(c.getLong(0) to c.getInt(1))
            }
        }
        return out
    }

    fun saveProgress(context: Context, workId: Long, offset: Int) {
        val handle = open(context) ?: return
        val values = ContentValues().apply {
            put("work_id", workId)
            put("offset", offset.coerceAtLeast(0))
            put("updated_at", System.currentTimeMillis())
        }
        runCatching { handle.insertWithOnConflict("progress", null, values, SQLiteDatabase.CONFLICT_REPLACE) }
    }
}
