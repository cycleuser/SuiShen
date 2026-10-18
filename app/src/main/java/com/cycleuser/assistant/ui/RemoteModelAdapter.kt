package com.cycleuser.assistant.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.cycleuser.assistant.databinding.ItemRemoteModelBinding
import com.cycleuser.assistant.llm.RemoteModel

/** The curated catalogue of one-tap downloads. */
class RemoteModelAdapter(
    private val installed: () -> Set<String>,
    private val busy: () -> Boolean,
    private val onDownload: (RemoteModel) -> Unit,
) : ListAdapter<RemoteModel, RemoteModelAdapter.Row>(DIFF) {

    class Row(val binding: ItemRemoteModelBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row =
        Row(ItemRemoteModelBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Row, position: Int) {
        val model = currentList[position]
        holder.binding.remoteName.text = model.label
        holder.binding.remoteNote.text = model.note
        holder.binding.remoteSize.text = model.prettySize
        val have = installed().contains(model.fileName)
        holder.binding.downloadButton.isEnabled = !have && !busy()
        holder.binding.downloadButton.setOnClickListener { onDownload(model) }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<RemoteModel>() {
            override fun areItemsTheSame(a: RemoteModel, b: RemoteModel): Boolean = a.id == b.id
            override fun areContentsTheSame(a: RemoteModel, b: RemoteModel): Boolean = a == b
        }
    }
}
