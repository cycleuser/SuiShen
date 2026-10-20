package com.cycleuser.suishen.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.cycleuser.suishen.R
import com.cycleuser.suishen.databinding.ItemLibraryHeaderBinding
import com.cycleuser.suishen.databinding.ItemLibraryWorkBinding
import com.cycleuser.suishen.library.Library
import java.util.Locale

/** A section heading or a work, so "continue reading" and the catalogue share one list. */
sealed class ShelfRow {
    data class Header(val text: String) : ShelfRow()

    /** [rowProgress] is the saved reading position in percent, or -1 when not started. */
    data class Work(val work: Library.Work, val rowProgress: Int = -1) : ShelfRow()
}

class LibraryAdapter(
    private val onOpen: (Library.Work) -> Unit,
) : ListAdapter<ShelfRow, RecyclerView.ViewHolder>(DIFF) {

    override fun getItemViewType(position: Int): Int =
        if (currentList[position] is ShelfRow.Header) TYPE_HEADER else TYPE_WORK

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            HeaderRow(ItemLibraryHeaderBinding.inflate(inflater, parent, false))
        } else {
            WorkRow(ItemLibraryWorkBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = currentList[position]) {
            is ShelfRow.Header -> (holder as HeaderRow).binding.headerText.text = row.text
            is ShelfRow.Work -> {
                val binding = (holder as WorkRow).binding
                binding.workTitle.text = row.work.label()
                if (row.rowProgress in 0..100) {
                    // Mid-book rows say how far in and show it as a bar; the title
                    // is already right above, so repeating it in the meta is noise.
                    binding.workMeta.text =
                        binding.root.context.getString(R.string.library_progress, row.rowProgress)
                    binding.workProgress.isVisible = true
                    binding.workProgress.setProgressCompat(row.rowProgress, false)
                } else {
                    binding.workMeta.text = buildString {
                        append(row.work.book)
                        if (row.work.lang.isNotBlank()) append(" · ").append(row.work.lang)
                        append(" · ")
                        append(
                            binding.root.context.getString(
                                R.string.library_chars,
                                compactChars(row.work.chars),
                            ),
                        )
                    }
                    binding.workProgress.isVisible = false
                }
                binding.root.setOnClickListener { onOpen(row.work) }
            }
        }
    }

    /** 436931 → "43.7万" on a Chinese phone, "437k" elsewhere; the DB keeps the raw number. */
    private fun compactChars(n: Int): String {
        val loc = Locale.getDefault()
        return if (loc.language == "zh") {
            when {
                n < 10_000 -> n.toString()
                n < 1_000_000 -> String.format(loc, "%.1f万", n / 10_000f)
                n < 100_000_000 -> String.format(loc, "%.0f万", n / 10_000f)
                else -> String.format(loc, "%.1f亿", n / 100_000_000f)
            }
        } else {
            when {
                n < 1_000 -> n.toString()
                n < 10_000 -> String.format(loc, "%.1fk", n / 1_000f)
                n < 10_000_000 -> String.format(loc, "%.0fk", n / 1_000f)
                else -> String.format(loc, "%.1fM", n / 1_000_000f)
            }
        }
    }

    class HeaderRow(val binding: ItemLibraryHeaderBinding) : RecyclerView.ViewHolder(binding.root)
    class WorkRow(val binding: ItemLibraryWorkBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_WORK = 1

        private val DIFF = object : DiffUtil.ItemCallback<ShelfRow>() {
            override fun areItemsTheSame(a: ShelfRow, b: ShelfRow): Boolean = when {
                a is ShelfRow.Header && b is ShelfRow.Header -> a.text == b.text
                a is ShelfRow.Work && b is ShelfRow.Work -> a.work.id == b.work.id
                else -> false
            }

            override fun areContentsTheSame(a: ShelfRow, b: ShelfRow): Boolean = a == b
        }
    }
}