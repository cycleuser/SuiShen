package com.cycleuser.suishen.ui

import android.graphics.Typeface
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.cycleuser.suishen.R
import com.cycleuser.suishen.agent.ChatItem
import com.cycleuser.suishen.databinding.ItemMessageBinding

/**
 * The transcript.
 *
 * Four kinds of row, one layout: the differences are only alignment, colour and
 * the meta label, and a single layout keeps long transcripts cheap to scroll.
 */
class MessageAdapter(
    private val showToolCalls: () -> Boolean,
    private val onLongPress: (ChatItem) -> Unit = {},
) : ListAdapter<ChatItem, MessageAdapter.Row>(DIFF) {

    class Row(val binding: ItemMessageBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row =
        Row(ItemMessageBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Row, position: Int) {
        val item = currentList[position]
        val binding = holder.binding
        val res = binding.root.resources

        // Two gestures, one per target, so neither gets in the other's way:
        // pressing on the text itself keeps Android's own selection handles (copy a
        // sentence, share a line), while pressing the bubble's padding or the small
        // role label opens the row menu (copy the whole row, quote it back).
        val rowMenu = View.OnLongClickListener {
            onLongPress(item)
            true
        }
        binding.bubble.setOnLongClickListener(rowMenu)
        binding.meta.setOnLongClickListener(rowMenu)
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
                // Hidden tool rows must not leave their padding behind: hiding the
                // bubble alone keeps the row alive with dead space per call.
                binding.bubble.isVisible = showToolCalls()
                binding.root.isVisible = showToolCalls()
            }

            is ChatItem.Note -> {
                // Notes read as quiet centered text, not as a quiet outlined card.
                binding.root.gravity = Gravity.CENTER_HORIZONTAL
                binding.bubble.setCardBackgroundColor(android.graphics.Color.TRANSPARENT)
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
