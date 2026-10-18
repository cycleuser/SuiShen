package com.cycleuser.assistant.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.cycleuser.assistant.databinding.ItemHubRepoBinding
import com.cycleuser.assistant.llm.HubRepo

/** Search results from ModelScope or the HF mirror. Tapping one lists its files. */
class HubRepoAdapter(
    private val meta: (HubRepo) -> String,
    private val onClick: (HubRepo) -> Unit,
) : ListAdapter<HubRepo, HubRepoAdapter.Row>(DIFF) {

    class Row(val binding: ItemHubRepoBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row =
        Row(ItemHubRepoBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Row, position: Int) {
        val repo = currentList[position]
        holder.binding.hubRepoName.text = repo.id
        holder.binding.hubRepoMeta.text = meta(repo)
        holder.binding.root.setOnClickListener { onClick(repo) }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<HubRepo>() {
            override fun areItemsTheSame(a: HubRepo, b: HubRepo): Boolean =
                a.source == b.source && a.id == b.id

            override fun areContentsTheSame(a: HubRepo, b: HubRepo): Boolean = a == b
        }
    }
}
