package com.cycleuser.suishen.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.cycleuser.suishen.databinding.ItemLibraryHeaderBinding
import com.cycleuser.suishen.databinding.ItemLibraryWorkBinding
import com.cycleuser.suishen.library.Library

/** A section heading or a work, so "continue reading" and the catalogue share one list. */
sealed class ShelfRow {
    data class Header(val text: String) : ShelfRow()
    data class Work(val work: Library.Work, val note: String = "") : ShelfRow()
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
                binding.workMeta.text = if (row.note.isNotBlank()) {
                    row.note
                } else {
                    buildString {
                        append(row.work.book)
                        if (row.work.lang.isNotBlank()) append(" · ").append(row.work.lang)
                        append(" · ").append(row.work.chars).append(" chars")
                    }
                }
                binding.root.setOnClickListener { onOpen(row.work) }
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
