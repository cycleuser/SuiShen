package com.cycleuser.assistant.ui

import android.graphics.Typeface
import android.view.Gravity
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.cycleuser.assistant.R
import com.cycleuser.assistant.agent.ChatItem
import com.cycleuser.assistant.databinding.ItemMessageBinding

/**
 * The transcript.
 *
 * Four kinds of row, one layout: the differences are only alignment, colour and
 * the meta label, and a single layout keeps long transcripts cheap to scroll.
 */
class MessageAdapter(
    private val showToolCalls: () -> Boolean,
) : ListAdapter<ChatItem, MessageAdapter.Row>(DIFF) {

    class Row(val binding: ItemMessageBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row =
        Row(ItemMessageBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Row, position: Int) {
        val item = currentList[position]
        val binding = holder.binding
        val res = binding.root.resources

        binding.meta.visibility = android.view.View.VISIBLE
        binding.text.typeface = Typeface.DEFAULT
        binding.text.textSize = 15f

        when (item) {
            is ChatItem.User -> {
                binding.root.gravity = Gravity.END
                binding.bubble.setCardBackgroundColor(
                    res.getColor(R.color.cu_primary_container, null)
                )
                binding.meta.text = res.getString(R.string.chat_role_you)
                binding.meta.setTextColor(res.getColor(R.color.cu_on_primary_container, null))
                binding.text.setTextColor(res.getColor(R.color.cu_on_primary_container, null))
                binding.text.text = item.text
                binding.bubble.visibility = android.view.View.VISIBLE
            }

            is ChatItem.Agent -> {
                binding.root.gravity = Gravity.START
                binding.bubble.setCardBackgroundColor(res.getColor(R.color.cu_surface_variant, null))
                binding.meta.text = res.getString(R.string.chat_role_agent)
                binding.meta.setTextColor(res.getColor(R.color.cu_on_surface_variant, null))
                binding.text.setTextColor(res.getColor(R.color.cu_on_surface, null))
                binding.text.text = item.text
                binding.bubble.visibility = android.view.View.VISIBLE
            }

            is ChatItem.Tool -> {
                binding.root.gravity = Gravity.START
                binding.bubble.setCardBackgroundColor(res.getColor(R.color.cu_surface_variant, null))
                binding.meta.text = "🔧 ${item.name}"
                binding.meta.setTextColor(res.getColor(R.color.cu_on_surface_variant, null))
                binding.text.setTextColor(res.getColor(R.color.cu_on_surface_variant, null))
                binding.text.typeface = Typeface.MONOSPACE
                binding.text.textSize = 12f
                binding.text.text = buildString {
                    if (item.args.isNotBlank() && item.args != "{}") append(item.args).append('\n')
                    append(item.result)
                }
                binding.bubble.visibility =
                    if (showToolCalls()) android.view.View.VISIBLE else android.view.View.GONE
            }

            is ChatItem.Note -> {
                binding.root.gravity = Gravity.CENTER_HORIZONTAL
                binding.bubble.setCardBackgroundColor(res.getColor(R.color.cu_surface, null))
                binding.meta.text = res.getString(R.string.chat_role_note) +
                    if (item.error) " ⚠" else ""
                binding.meta.setTextColor(res.getColor(R.color.cu_on_surface_variant, null))
                binding.text.setTextColor(res.getColor(R.color.cu_on_surface_variant, null))
                binding.text.textSize = 12f
                binding.text.text = item.text
                binding.bubble.visibility = android.view.View.VISIBLE
            }
        }
    }

    override fun getItemCount(): Int = super.getItemCount()

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<ChatItem>() {
            override fun areItemsTheSame(a: ChatItem, b: ChatItem): Boolean = a === b
            override fun areContentsTheSame(a: ChatItem, b: ChatItem): Boolean = a == b
        }
    }
}
