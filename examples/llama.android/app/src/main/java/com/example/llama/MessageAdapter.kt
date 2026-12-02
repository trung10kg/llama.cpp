package com.example.llama

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView

data class Message(
    val id: String,
    val content: String,
    val isUser: Boolean,
    val done: Boolean = true,
)

/** Qwen3 output split into its <think> part and the visible answer. */
data class SplitReply(val thinking: String?, val answer: String, val stillThinking: Boolean) {
    companion object {
        private const val OPEN = "<think>"
        private const val CLOSE = "</think>"

        fun of(content: String): SplitReply {
            val open = content.indexOf(OPEN)
            if (open < 0) return SplitReply(null, content.trim(), false)
            val close = content.indexOf(CLOSE, open)
            if (close < 0) {
                return SplitReply(content.substring(open + OPEN.length).trim(), "", true)
            }
            val think = content.substring(open + OPEN.length, close).trim()
            val answer = content.substring(close + CLOSE.length).trim()
            return SplitReply(think.ifBlank { null }, answer, false)
        }
    }
}

class MessageAdapter(
    private val messages: List<Message>,
    private val onCopy: (String) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val expandedThinking = mutableSetOf<String>()

    companion object {
        private const val VIEW_TYPE_USER = 1
        private const val VIEW_TYPE_ASSISTANT = 2
    }

    override fun getItemViewType(position: Int): Int =
        if (messages[position].isUser) VIEW_TYPE_USER else VIEW_TYPE_ASSISTANT

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_USER) {
            UserVH(inflater.inflate(R.layout.item_message_user, parent, false))
        } else {
            AssistantVH(inflater.inflate(R.layout.item_message_assistant, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val message = messages[position]
        when (holder) {
            is UserVH -> holder.content.text = message.content
            is AssistantVH -> bindAssistant(holder, message)
        }
    }

    private fun bindAssistant(h: AssistantVH, m: Message) {
        val ctx = h.itemView.context
        val reply = SplitReply.of(m.content)
        val codeBg = ContextCompat.getColor(ctx, R.color.chat_code_bg)

        // thinking section: open while streaming it, collapsed afterwards unless the user expanded it
        val showThinking = reply.thinking != null || (reply.stillThinking && !m.done)
        h.thinkHeader.visibility = if (showThinking) View.VISIBLE else View.GONE
        if (showThinking) {
            val expanded = reply.stillThinking || m.id in expandedThinking
            h.thinkTitle.setText(if (reply.stillThinking && !m.done) R.string.think_running else R.string.think_done)
            h.thinkChevron.rotation = if (expanded) 180f else 0f
            h.thinkContent.visibility = if (expanded && !reply.thinking.isNullOrEmpty()) View.VISIBLE else View.GONE
            h.thinkContent.text = reply.thinking ?: ""
            h.thinkHeader.setOnClickListener {
                if (!expandedThinking.add(m.id)) expandedThinking.remove(m.id)
                val pos = h.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) notifyItemChanged(pos)
            }
        }

        val answer = reply.answer
        h.content.setTextIsSelectable(m.done)
        h.content.text = when {
            answer.isNotEmpty() -> Markdown.render(answer, codeBg)
            !m.done && !reply.stillThinking -> "●"
            else -> ""
        }
        h.content.visibility = if (h.content.text.isEmpty()) View.GONE else View.VISIBLE

        h.copy.visibility = if (m.done && answer.isNotEmpty()) View.VISIBLE else View.GONE
        h.copy.setOnClickListener { onCopy(answer) }
    }

    override fun getItemCount(): Int = messages.size

    class UserVH(view: View) : RecyclerView.ViewHolder(view) {
        val content: TextView = view.findViewById(R.id.msg_content)
    }

    class AssistantVH(view: View) : RecyclerView.ViewHolder(view) {
        val content: TextView = view.findViewById(R.id.msg_content)
        val thinkHeader: View = view.findViewById(R.id.think_header)
        val thinkTitle: TextView = view.findViewById(R.id.think_title)
        val thinkChevron: ImageView = view.findViewById(R.id.think_chevron)
        val thinkContent: TextView = view.findViewById(R.id.think_content)
        val copy: ImageButton = view.findViewById(R.id.btn_copy)
    }
}
