package com.carspot.player.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.carspot.player.R
import com.carspot.player.databinding.ItemPlaylistBinding
import com.carspot.player.model.SpotifyPlaylist
import com.carspot.player.util.ImageLoader

class PlaylistAdapter(
    private val imageLoader: ImageLoader,
    private val onClick: (SpotifyPlaylist) -> Unit
) : ListAdapter<SpotifyPlaylist, PlaylistAdapter.PlaylistViewHolder>(DiffCallback) {

    var activeContextUri: String? = null
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PlaylistViewHolder {
        val binding = ItemPlaylistBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return PlaylistViewHolder(binding)
    }

    override fun onBindViewHolder(holder: PlaylistViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class PlaylistViewHolder(
        private val binding: ItemPlaylistBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: SpotifyPlaylist) {
            val ctx = binding.root.context
            binding.tvPlaylistName.text = item.name
            binding.tvPlaylistSubtitle.text = if (item.isLikedSongs) {
                "Your Saved Tracks"
            } else if (item.trackCount > 0) {
                "${item.trackCount} songs"
            } else {
                item.ownerName.ifBlank { "Playlist" }
            }

            if (item.isLikedSongs) {
                binding.ivCover.setTag(null)
                binding.ivCover.setImageResource(R.drawable.ic_liked)
            } else {
                imageLoader.load(item.imageUrl, binding.ivCover, R.drawable.ic_car_music)
            }

            val isActive = activeContextUri != null && activeContextUri == item.uri
            binding.rowRoot.setBackgroundColor(
                ContextCompat.getColor(ctx, if (isActive) R.color.bg_selected else R.color.bg_surface)
            )
            binding.tvPlaylistName.setTextColor(
                ContextCompat.getColor(ctx, if (isActive) R.color.spotify_green else R.color.text_primary)
            )

            binding.root.setOnClickListener { onClick(item) }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<SpotifyPlaylist>() {
        override fun areItemsTheSame(oldItem: SpotifyPlaylist, newItem: SpotifyPlaylist): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: SpotifyPlaylist, newItem: SpotifyPlaylist): Boolean =
            oldItem == newItem
    }
}
