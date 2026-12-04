package com.lifenet.mesh

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/** Display data for one directly connected phone on the Network tab. */
data class PeerRow(
    val name: String,
    val details: String,   // e.g. "Battery 82% · Link 100% · 2 peers"
    val score: String,     // routing score, already formatted
    val preferred: Boolean, // true for the phone the relay logic would pick first
)

class PeerAdapter : RecyclerView.Adapter<PeerAdapter.Holder>() {

    private var rows: List<PeerRow> = emptyList()

    /** The list is tiny (direct neighbors only), so a full refresh is fine. */
    fun submit(newRows: List<PeerRow>) {
        rows = newRows
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_peer, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(rows[position])

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val name: TextView = view.findViewById(R.id.peerName)
        private val details: TextView = view.findViewById(R.id.peerDetails)
        private val score: TextView = view.findViewById(R.id.peerScore)
        private val preferred: TextView = view.findViewById(R.id.peerPreferred)

        fun bind(row: PeerRow) {
            name.text = row.name
            details.text = row.details
            score.text = row.score
            preferred.visibility = if (row.preferred) View.VISIBLE else View.GONE
        }
    }
}
