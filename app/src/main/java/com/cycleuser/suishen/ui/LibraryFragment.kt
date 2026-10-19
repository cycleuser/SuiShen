package com.cycleuser.suishen.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.cycleuser.suishen.R
import com.cycleuser.suishen.databinding.FragmentLibraryBinding
import com.cycleuser.suishen.library.Library
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The shelf: search the two collections, open a work, read it.
 *
 * Same database the agent's `library_search` / `library_read` tools use, so what
 * you find by hand is what the model can quote, and vice versa.
 */
class LibraryFragment : Fragment() {

    private var _binding: FragmentLibraryBinding? = null
    private val binding get() = _binding!!
    private lateinit var adapter: LibraryAdapter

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

        binding.librarySearch.setOnClickListener { search() }
        binding.libraryToolbar.inflateMenu(R.menu.reader_menu)
        binding.libraryToolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_reader_notes) {
                startActivity(android.content.Intent(requireContext(), NotesActivity::class.java))
                true
            } else {
                false
            }
        }
        binding.libraryInput.setOnEditorActionListener { _, _, _ -> search(); true }

        loadShelf()
    }

    private fun loadShelf() {
        val context = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            val summary = withContext(Dispatchers.IO) { Library.summary(context) }
            if (summary == null) {
                binding.libraryStatus.text = getString(R.string.library_missing)
                adapter.submitList(emptyList())
                return@launch
            }
            val (total, books) = summary
            binding.libraryStatus.text = getString(
                R.string.library_summary,
                total,
                books.joinToString(" · ") { "${it.first} ${it.second}" },
            )
            val recent = withContext(Dispatchers.IO) { Library.continueReading(context, 5) }
            val all = withContext(Dispatchers.IO) { Library.shelf(context) }
            val rows = mutableListOf<ShelfRow>()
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
            rows.add(ShelfRow.Header(getString(R.string.library_all, total)))
            all.forEach { rows.add(ShelfRow.Work(it)) }
            adapter.submitList(rows)
        }
    }

    private fun search() {
        val query = binding.libraryInput.text?.toString()?.trim().orEmpty()
        if (query.isEmpty()) {
            loadShelf()
            return
        }
        val context = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            val hits = withContext(Dispatchers.IO) { Library.search(context, query, 60) }
            adapter.submitList(hits.map { ShelfRow.Work(it) })
            binding.libraryStatus.text = if (hits.isEmpty()) {
                getString(R.string.library_nothing)
            } else {
                getString(R.string.library_hits, hits.size, query)
            }
        }
    }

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
