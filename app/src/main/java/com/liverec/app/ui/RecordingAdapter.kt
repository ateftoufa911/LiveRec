package com.liverec.app.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.liverec.app.databinding.ItemRecordingBinding
import com.liverec.app.model.RecordingEntry

class RecordingAdapter(
    private val onOpenClick: (RecordingEntry) -> Unit
) : ListAdapter<RecordingEntry, RecordingAdapter.RecViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecViewHolder {
        val binding = ItemRecordingBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return RecViewHolder(binding)
    }

    override fun onBindViewHolder(holder: RecViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class RecViewHolder(
        private val binding: ItemRecordingBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: RecordingEntry) {
            binding.tvRecFileName.text = item.fileName
            binding.tvRecDetails.text = item.formattedDetails()
            binding.btnOpenRec.setOnClickListener {
                onOpenClick(item)
            }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<RecordingEntry>() {
        override fun areItemsTheSame(oldItem: RecordingEntry, newItem: RecordingEntry): Boolean {
            return oldItem.id == newItem.id
        }

        override fun areContentsTheSame(oldItem: RecordingEntry, newItem: RecordingEntry): Boolean {
            return oldItem == newItem
        }
    }
}
