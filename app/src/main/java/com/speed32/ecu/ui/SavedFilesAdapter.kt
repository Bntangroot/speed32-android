package com.speed32.ecu.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.speed32.ecu.databinding.ItemSavedFileBinding
import com.speed32.ecu.model.SavedCsvFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SavedFilesAdapter(
    private val onShareClick: (SavedCsvFile) -> Unit,
    private val onDeleteClick: (SavedCsvFile) -> Unit
) : RecyclerView.Adapter<SavedFilesAdapter.FileViewHolder>() {

    private val items = mutableListOf<SavedCsvFile>()
    private val dateFmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())

    fun submitList(newItems: List<SavedCsvFile>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FileViewHolder {
        val binding = ItemSavedFileBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return FileViewHolder(binding)
    }

    override fun onBindViewHolder(holder: FileViewHolder, position: Int) {
        val item = items[position]
        val kb = item.sizeBytes / 1024.0
        holder.binding.tvFileName.text = item.name
        holder.binding.tvFileMeta.text = String.format(
            Locale.US,
            "%.1f KB  •  %s",
            kb,
            dateFmt.format(Date(item.lastModifiedMs))
        )
        holder.binding.btnItemShare.setOnClickListener { onShareClick(item) }
        holder.binding.btnItemDelete.setOnClickListener { onDeleteClick(item) }
    }

    override fun getItemCount(): Int = items.size

    class FileViewHolder(val binding: ItemSavedFileBinding) : RecyclerView.ViewHolder(binding.root)
}
