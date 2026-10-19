package com.cycleuser.suishen.agent.tools

import com.cycleuser.suishen.agent.ToolCategory
import com.cycleuser.suishen.agent.ToolSpec
import com.cycleuser.suishen.library.Library
import com.cycleuser.suishen.control.AppContextHolder

/**
 * Reading on the shelf: find a work, read it, find a phrase in it.
 *
 * Three tools rather than one search-everything tool, because the corpus is a
 * thousand whole books: dumping matches would fill the context with the wrong
 * passages. The model is expected to search, then read, then answer with the title
 * it actually read.
 */
object LibraryTools {

    fun all(): List<ToolSpec> = listOf(
        ToolSpec(
            name = "library_search",
            signature = "query, limit",
            description = "Find works on the offline shelf (public-domain classics and Nobel laureates). " +
                "query matches title, author, year or collection; separate words to narrow. " +
                "Returns id, author, title, collection and length. Use library_read next.",
            category = ToolCategory.LIBRARY,
        ) { args ->
            val query = args.str("query", "q", "text", "title", "author")
                ?: return@ToolSpec "error: library_search needs query"
            val context = AppContextHolder.context ?: return@ToolSpec "error: no context"
            if (!Library.available(context)) {
                return@ToolSpec "error: no shelf on this phone (run scripts/build_library.py and push library.db)"
            }
            val limit = args.int("limit", "count", "n") ?: 8
            val hits = Library.search(context, query, limit)
            if (hits.isEmpty()) return@ToolSpec "no works matched \"$query\""
            buildString {
                append(hits.size).append(" works:\n")
                for (w in hits) {
                    append(w.id).append(" | ").append(w.author).append(" | ").append(w.title)
                        .append(" | ").append(w.book)
                    if (w.year.isNotBlank()) append(" | ").append(w.year)
                    append(" | ").append(w.chars).append(" chars\n")
                }
            }.trimEnd()
        },

        ToolSpec(
            name = "library_read",
            signature = "id, start, chars",
            description = "Read a slice of a work found with library_search. start is a character offset " +
                "(1 = beginning), chars defaults to 2000. Returns the text plus where it came from.",
            category = ToolCategory.LIBRARY,
        ) { args ->
            val id = args.int("id", "work_id", "work", "index")?.toLong()
                ?: return@ToolSpec "error: library_read needs the id from library_search"
            val context = AppContextHolder.context ?: return@ToolSpec "error: no context"
            val start = args.int("start", "from", "offset") ?: 1
            val chars = args.int("chars", "length", "size") ?: 2000
            val hit = Library.read(context, id, start, chars)
                ?: return@ToolSpec "error: no work with id $id"
            val (work, body) = hit
            buildString {
                append(work.author).append("《").append(work.title).append("》 (")
                    .append(work.book).append(", ").append(work.chars).append(" chars total, ")
                    .append("showing ").append(start).append('-').append(start + body.length - 1)
                    .append(")\n\n")
                append(body)
            }
        },

        ToolSpec(
            name = "library_find",
            signature = "id, phrase",
            description = "Find a phrase inside one work and return a few snippets with context. " +
                "Use it after library_read to quote the exact lines.",
            category = ToolCategory.LIBRARY,
        ) { args ->
            val id = args.int("id", "work_id", "work")?.toLong()
                ?: return@ToolSpec "error: library_find needs the id"
            val phrase = args.str("phrase", "query", "text", "q")
                ?: return@ToolSpec "error: library_find needs phrase"
            val context = AppContextHolder.context ?: return@ToolSpec "error: no context"
            val hit = Library.find(context, id, phrase, args.int("limit", "count") ?: 4)
                ?: return@ToolSpec "error: no work with id $id"
            val (work, snippets) = hit
            if (snippets.isEmpty()) return@ToolSpec "no \"$phrase\" in ${work.title}"
            buildString {
                append(snippets.size).append(" passages in ").append(work.author)
                    .append("《").append(work.title).append("》:\n")
                snippets.forEachIndexed { i, s -> append(i + 1).append(". ...").append(s).append("...\n") }
            }.trimEnd()
        },
    )
}
