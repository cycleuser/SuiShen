package com.cycleuser.assistant.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.cycleuser.assistant.R
import com.cycleuser.assistant.databinding.ItemSenseModelBinding
import com.cycleuser.assistant.llm.SenseEngine
import com.cycleuser.assistant.llm.SenseModel

/**
 * The sensory models: one row per model that can hear or see.
 *
 * The button does one of three things depending on the state, because there are
 * only three things to do with a 3 GB pair: fetch it, switch to it, or leave it
 * alone.
 */
class SenseModelAdapter(
    private val installed: (SenseModel) -> Boolean,
    private val active: (SenseModel) -> Boolean,
    private val busy: () -> Boolean,
    private val onDownload: (SenseModel) -> Unit,
    private val onUse: (SenseModel) -> Unit,
) : ListAdapter<SenseModel, SenseModelAdapter.Row>(DIFF) {

    class Row(val binding: ItemSenseModelBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row =
        Row(ItemSenseModelBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Row, position: Int) {
        val model = currentList[position]
        val res = holder.binding.root.resources
        val have = installed(model)
        val inUse = active(model)

        holder.binding.senseName.text = model.label
        holder.binding.senseNote.text = model.note
        holder.binding.senseState.text = when {
            inUse -> res.getString(R.string.sense_state_active, model.prettySize)
            have -> res.getString(R.string.sense_state_installed, model.prettySize)
            else -> res.getString(R.string.sense_state_missing, model.prettySize)
        }

        holder.binding.senseButton.text = when {
            inUse -> res.getString(R.string.models_active)
            have -> res.getString(
                if (model.slot == SenseEngine.Slot.EARS) R.string.sense_use_ears
                else R.string.sense_use_eyes,
            )
            else -> res.getString(R.string.models_download)
        }
        holder.binding.senseButton.isEnabled = !inUse && !(busy() && !have)
        holder.binding.senseButton.setOnClickListener {
            if (have) onUse(model) else onDownload(model)
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<SenseModel>() {
            override fun areItemsTheSame(a: SenseModel, b: SenseModel): Boolean = a.id == b.id
            override fun areContentsTheSame(a: SenseModel, b: SenseModel): Boolean = a == b
        }
    }
}
