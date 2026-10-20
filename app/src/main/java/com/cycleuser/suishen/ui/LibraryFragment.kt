package com.cycleuser.suishen.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.cycleuser.suishen.R
import com.cycleuser.suishen.databinding.FragmentLibraryBinding
import com.cycleuser.suishen.library.Library
import com.google.android.material.chip.Chip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The shelf: filter the collections, search inside them, open a work, read it.
 *
 * Same database the agent's `library_search` / `library_read` tools use, so what
 * you find by hand is what the model can quote, and vice versa.
 */
class LibraryFragment : Fragment() {

    private var _binding: FragmentLibraryBinding? = null
    private val binding get() = _binding!!
    private lateinit var adapter: LibraryAdapter

    /** Collection currently filtered in, or null for the whole shelf. */
    private var book: String? = null
    private var chipsFor: List<String> = emptyList()
    private val chipNames = mutableMapOf<Int, String>()
    private var searchJob: Job? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentLibraryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        adapter = LibraryAdapter { work -> open(work) }
        binding.libraryList.layoutManager = LinearLayoutManager(requireContext())
        binding.libraryList.adapter = adapter

        binding.librarySearch.setOnClickListener {
            searchJob?.cancel()
            search()
        }
        // Search while typing: with a few thousand titles on the shelf, hunting for
        // "马原" should not require pressing a button after every character.
        binding.libraryInput.doAfterTextChanged {
            searchJob?.cancel()
            searchJob = viewLifecycleOwner.lifecycleScope.launch {
                delay(260)
                search()
            }
        }
        binding.libraryInput.setOnEditorActionListener { _, _, _ ->
            searchJob?.cancel()
            search()
            true
        }
        binding.libraryToolbar.inflateMenu(R.menu.reader_menu)
        binding.libraryToolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_reader_notes) {
                startActivity(android.content.Intent(requireContext(), NotesActivity::class.java))
                true
            } else {
                false
            }
        }

        loadShelf()
    }

    /** First load: what is on the device at all, plus the chips to filter it. */
    private fun loadShelf() {
        val context = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            val summary = withContext(Dispatchers.IO) { Library.summary(context) }
            if (summary == null) {
                binding.libraryStatus.text = getString(R.string.library_missing)
                binding.libraryChips.isVisible = false
                adapter.submitList(emptyList())
                return@launch
            }
            val (total, books) = summary
            binding.libraryStatus.text = getString(
                R.string.library_summary,
                total,
                books.joinToString(" · ") { "${it.first} ${it.second}" },
            )
            buildChips(books)
            loadRows()
        }
    }

    private fun buildChips(books: List<Pair<String, Int>>) {
        val names = listOf("" to getString(R.string.library_chip_all)) +
            books.map { it.first to "${it.first} ${it.second}" }
        val group = binding.libraryChips
        // The chips live in the view; the memory of having built them lives in the
        // fragment, and switching tabs throws the view away and keeps the fragment.
        // So remembered names only count as "already built" when this group really
        // holds them - otherwise the second visit to the shelf has no chips at all.
        if (chipsFor == names.map { it.first } && group.childCount == names.size) return
        chipsFor = names.map { it.first }
        group.removeAllViews()
        chipNames.clear()
        val inflater = LayoutInflater.from(requireContext())
        for ((name, label) in names) {
            val chip = inflater.inflate(R.layout.item_library_chip, group, false) as Chip
            chip.id = View.generateViewId()
            chip.text = label
            chipNames[chip.id] = name
            group.addView(chip)
        }
        group.setOnCheckedStateChangeListener { _, checked ->
            // Deselecting the active chip means "back to everything".
            book = checked.firstOrNull()?.let { chipNames[it] }?.takeIf { it.isNotEmpty() }
            searchJob?.cancel()
            loadRows()
        }
        // A rebuilt view has to show the filter that is actually in force, not the
        // first chip, or the shelf is filtered while the chips claim it is not.
        val wanted = chipNames.entries.firstOrNull { it.value == (book ?: "") }?.key
            ?: group.getChildAt(0).id
        group.check(wanted)
    }

    /** The list itself: the search results, or the shelf filtered by collection. */
    private fun loadRows() {
        val context = requireContext()
        val query = binding.libraryInput.text?.toString()?.trim().orEmpty()
        viewLifecycleOwner.lifecycleScope.launch {
            if (query.isNotEmpty()) {
                val hits = withContext(Dispatchers.IO) { Library.search(context, query, 80) }
                    .filter { book == null || it.book == book }
                adapter.submitList(hits.map { ShelfRow.Work(it) })
                binding.libraryStatus.text = if (hits.isEmpty()) {
                    getString(R.string.library_nothing)
                } else {
                    getString(R.string.library_hits, hits.size, query)
                }
                return@launch
            }
            val all = withContext(Dispatchers.IO) { Library.shelf(context, book, 5000) }
            val rows = mutableListOf<ShelfRow>()
            if (book == null) {
                val recent = withContext(Dispatchers.IO) { Library.continueReading(context, 5) }
                if (recent.isNotEmpty()) {
                    rows.add(ShelfRow.Header(getString(R.string.library_continue)))
                    recent.forEach { (work, percent) ->
                        rows.add(
                            ShelfRow.Work(
                                work,
                                getString(
                                    R.string.library_progress,
                                    percent,
                                    work.author,
                                    work.title,
                                ),
                            )
                        )
                    }
                }
            }
            rows.add(
                ShelfRow.Header(
                    if (book == null) getString(R.string.library_all, all.size)
                    else getString(R.string.library_collection, book ?: "", all.size)
                )
            )
            all.forEach { rows.add(ShelfRow.Work(it)) }
            adapter.submitList(rows)
        }
    }

    private fun search() = loadRows()

    private fun open(work: Library.Work) {
        startActivity(
            android.content.Intent(requireContext(), ReaderActivity::class.java)
                .putExtra(ReaderActivity.EXTRA_WORK_ID, work.id)
        )
    }

    override fun onDestroyView() {
        adapter.submitList(emptyList())
        _binding = null
        super.onDestroyView()
    }
}
