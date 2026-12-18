package com.carspot.player.model

data class SpotifyPlaylist(
    val id: String,
    val uri: String,
    val name: String,
    val trackCount: Int,
    val imageUrl: String?,
    val ownerName: String,
    val isLikedSongs: Boolean = false
)

data class SpotifyTrack(
    val id: String,
    val uri: String,
    val name: String,
    val artistName: String,
    val albumName: String,
    val imageUrl: String?,
    val durationMs: Long
)

data class SpotifyDevice(
    val id: String,
    val name: String,
    val type: String,
    val isActive: Boolean,
    val volumePercent: Int
)

enum class RepeatMode(val apiValue: String, val label: String) {
    OFF("off", "Off"),
    CONTEXT("context", "All"),
    TRACK("track", "One");

    fun next(): RepeatMode = when (this) {
        OFF -> CONTEXT
        CONTEXT -> TRACK
        TRACK -> OFF
    }

    companion object {
        fun fromString(value: String?): RepeatMode = when (value?.lowercase()) {
            "context" -> CONTEXT
            "track" -> TRACK
            else -> OFF
        }
    }
}

data class SavedPlaybackState(
    val contextUri: String? = null,
    val contextName: String? = null,
    val trackUri: String? = null,
    val trackName: String? = null,
    val artistName: String? = null,
    val albumArtUrl: String? = null,
    val durationMs: Long = 0L,
    val positionMs: Long = 0L,
    val trackIndex: Int = 0,
    val shuffleEnabled: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val wasPlaying: Boolean = false,
    val preferredDeviceId: String? = null,
    val autoResumeOnBoot: Boolean = false,
    val updatedAtMs: Long = 0L
)

data class PlayerUiState(
    val isConnected: Boolean = false,
    val isLoggedIn: Boolean = false,
    val requiresReauth: Boolean = false,
    val isPlaying: Boolean = false,
    val isLoading: Boolean = false,
    val statusMessage: String = "Ready",
    val engineStatus: String = "Initializing…",
    val activeDeviceId: String? = null,
    val activeDeviceName: String = "CarSpot Tbox",
    val currentTrack: SpotifyTrack? = null,
    val currentContextUri: String? = null,
    val currentContextName: String? = null,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val shuffleEnabled: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.OFF
)
