package com.cycleuser.suishen.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.cycleuser.suishen.R
import com.cycleuser.suishen.databinding.ItemModelBinding
import com.cycleuser.suishen.llm.LocalModel

/** Installed GGUFs, with the active one marked. */
class LocalModelAdapter(
    private val activePath: () -> String?,
    private val onUse: (LocalModel) -> Unit,
    private val onDelete: (LocalModel) -> Unit,
) : ListAdapter<LocalModel, LocalModelAdapter.Row>(DIFF) {

    class Row(val binding: ItemModelBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row =
        Row(ItemModelBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Row, position: Int) {
        val model = currentList[position]
        val res = holder.binding.root.resources
        val isActive = activePath() == model.path

        holder.binding.modelName.text = model.displayName
        holder.binding.modelMeta.text = buildString {
            append(model.prettySize)
            if (model.bundled) append(" • ").append(res.getString(R.string.models_bundled))
            if (isActive) append(" • ").append(res.getString(R.string.models_active))
        }
        // The active model reads as a status ("In use"), not as a second dead
        // button. Delete stays live even for it: confirmDelete unloads first.
        holder.binding.primaryButton.text = if (isActive) {
            res.getString(R.string.models_in_use)
        } else {
            res.getString(R.string.models_use)
        }
        holder.binding.primaryButton.isEnabled = !isActive
        holder.binding.primaryButton.setOnClickListener { onUse(model) }
        holder.binding.secondaryButton.setOnClickListener { onDelete(model) }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<LocalModel>() {
            override fun areItemsTheSame(a: LocalModel, b: LocalModel): Boolean = a.path == b.path
            override fun areContentsTheSame(a: LocalModel, b: LocalModel): Boolean = a == b
        }
    }
}
