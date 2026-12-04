package com.lifenet.mesh

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/** One row in the chat list: either a message bubble or a centered system note. */
sealed class ChatItem {
    data class Message(
        val sender: String,
        val text: String,
        val meta: String,       // e.g. "14:32 · via 1 relay", already formatted
        val outgoing: Boolean,
    ) : ChatItem()

    data class Note(val text: String) : ChatItem()
}

/** Renders ChatItem rows: sent bubbles (right), received bubbles (left), notes (centered). */
class ChatAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = mutableListOf<ChatItem>()

    fun add(item: ChatItem) {
        items.add(item)
        notifyItemInserted(items.lastIndex)
    }

    override fun getItemCount(): Int = items.size

    override fun getItemViewType(position: Int): Int = when (val item = items[position]) {
        is ChatItem.Message -> if (item.outgoing) TYPE_OUT else TYPE_IN
        is ChatItem.Note -> TYPE_NOTE
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_OUT -> MessageHolder(inflater.inflate(R.layout.item_message_out, parent, false))
            TYPE_IN -> MessageHolder(inflater.inflate(R.layout.item_message_in, parent, false))
            else -> NoteHolder(inflater.inflate(R.layout.item_system, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is ChatItem.Message -> (holder as MessageHolder).bind(item)
            is ChatItem.Note -> (holder as NoteHolder).bind(item)
        }
    }

    private class MessageHolder(view: View) : RecyclerView.ViewHolder(view) {
        // senderText only exists in the received-bubble layout.
        private val sender: TextView? = view.findViewById(R.id.senderText)
        private val body: TextView = view.findViewById(R.id.messageText)
        private val meta: TextView = view.findViewById(R.id.metaText)

        fun bind(item: ChatItem.Message) {
            sender?.text = item.sender
            body.text = item.text
            meta.text = item.meta
        }
    }

    private class NoteHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val note: TextView = view.findViewById(R.id.noteText)
        fun bind(item: ChatItem.Note) {
            note.text = item.text
        }
    }

    private companion object {
        const val TYPE_OUT = 0
        const val TYPE_IN = 1
        const val TYPE_NOTE = 2
    }
}
