package com.carspot.player.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.carspot.player.R
import com.carspot.player.databinding.ItemTrackBinding
import com.carspot.player.model.SpotifyTrack
import com.carspot.player.util.ImageLoader
import java.util.Locale

class TrackAdapter(
    private val imageLoader: ImageLoader,
    private val onClick: (SpotifyTrack, Int) -> Unit
) : ListAdapter<SpotifyTrack, TrackAdapter.TrackViewHolder>(DiffCallback) {

    var activeTrackUri: String? = null
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TrackViewHolder {
        val binding = ItemTrackBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return TrackViewHolder(binding)
    }

    override fun onBindViewHolder(holder: TrackViewHolder, position: Int) {
        holder.bind(getItem(position), position)
    }

    inner class TrackViewHolder(
        private val binding: ItemTrackBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: SpotifyTrack, position: Int) {
            val ctx = binding.root.context
            binding.tvTrackName.text = item.name
            binding.tvTrackArtist.text = item.artistName
            binding.tvTrackDuration.text = formatDuration(item.durationMs)
            imageLoader.load(item.imageUrl, binding.ivTrackCover, R.drawable.ic_car_music)

            val isActive = activeTrackUri != null && activeTrackUri == item.uri
            binding.rowRoot.setBackgroundColor(
                ContextCompat.getColor(ctx, if (isActive) R.color.bg_selected else R.color.bg_surface)
            )
            binding.tvTrackName.setTextColor(
                ContextCompat.getColor(ctx, if (isActive) R.color.spotify_green else R.color.text_primary)
            )

            binding.root.setOnClickListener { onClick(item, position) }
        }
    }

    private fun formatDuration(ms: Long): String {
        if (ms <= 0L) return ""
        val totalSec = ms / 1000L
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        return String.format(Locale.US, "%d:%02d", mins, secs)
    }

    private object DiffCallback : DiffUtil.ItemCallback<SpotifyTrack>() {
        override fun areItemsTheSame(oldItem: SpotifyTrack, newItem: SpotifyTrack): Boolean =
            oldItem.uri == newItem.uri

        override fun areContentsTheSame(oldItem: SpotifyTrack, newItem: SpotifyTrack): Boolean =
            oldItem == newItem
    }
}
