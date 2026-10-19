package com.cycleuser.suishen.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.cycleuser.suishen.databinding.ActivityNotesBinding
import com.cycleuser.suishen.databinding.ItemNoteBinding
import com.cycleuser.suishen.library.Notes
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Everything kept from the shelf, newest first. Tap to reread, long-press to delete. */
class NotesActivity : AppCompatActivity() {

    private lateinit var binding: ActivityNotesBinding
    private val adapter = NoteAdapter { note -> open(note) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityNotesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        com.cycleuser.suishen.util.Insets.apply(binding.root)
        binding.notesToolbar.setNavigationOnClickListener { finish() }
        binding.notesList.layoutManager = LinearLayoutManager(this)
        binding.notesList.adapter = adapter
        reload()
    }

    private fun reload() {
        lifecycleScope.launch {
            val notes = withContext(Dispatchers.IO) { Notes.all(this@NotesActivity) }
            adapter.submitList(notes)
            binding.notesEmpty.visibility = if (notes.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
        }
    }

    private fun open(note: Notes.Note) {
        startActivity(
            Intent(this, ReaderActivity::class.java).putExtra(ReaderActivity.EXTRA_WORK_ID, note.workId)
        )
    }

    private inner class NoteAdapter(
        private val onOpen: (Notes.Note) -> Unit,
    ) : ListAdapter<Notes.Note, NoteAdapter.Row>(DIFF) {

        inner class Row(val binding: ItemNoteBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row =
            Row(ItemNoteBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: Row, position: Int) {
            val note = currentList[position]
            holder.binding.noteQuote.text = buildString {
                append('“'); append(note.quote.take(160)); append('”')
            }
            holder.binding.noteBody.text = note.body.ifBlank { "—" }
            holder.binding.noteMeta.text = buildString {
                append(note.author).append('《').append(note.title).append('》')
                append(" · ")
                append(SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(note.createdAt)))
            }
            holder.binding.root.setOnClickListener { onOpen(note) }
            holder.binding.root.setOnLongClickListener {
                MaterialAlertDialogBuilder(this@NotesActivity)
                    .setMessage(com.cycleuser.suishen.R.string.notes_delete_confirm)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(com.cycleuser.suishen.R.string.notes_delete) { _, _ ->
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) { Notes.delete(this@NotesActivity, note.id) }
                            reload()
                        }
                    }
                    .show()
                true
            }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<Notes.Note>() {
            override fun areItemsTheSame(a: Notes.Note, b: Notes.Note): Boolean = a.id == b.id
            override fun areContentsTheSame(a: Notes.Note, b: Notes.Note): Boolean = a == b
        }
    }
}
