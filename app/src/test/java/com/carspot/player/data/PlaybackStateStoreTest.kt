package com.carspot.player.data

import com.carspot.player.model.RepeatMode
import com.carspot.player.model.SavedPlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PlaybackStateStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeKeyValueStore : KeyValueStore {
        private val map = mutableMapOf<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putStringCommit(key: String, value: String) {
            map[key] = value
        }
        fun clear() = map.clear()
    }

    @Test
    fun saveAndLoad_roundTripPreservesAllFields() {
        val backupFile = File(tempFolder.root, "playback_state.json")
        val kv = FakeKeyValueStore()
        val store = PlaybackStateStore(backupFile, kv)

        val expected = SavedPlaybackState(
            contextUri = "spotify:playlist:37i9dQZF1DXcBWIGoYBM5M",
            contextName = "Today's Top Hits",
            trackUri = "spotify:track:4uLU6hMCjMI75M1A2tKUQC",
            trackName = "Never Gonna Give You Up",
            artistName = "Rick Astley",
            albumArtUrl = "https://i.scdn.co/image/abc123",
            durationMs = 213000L,
            positionMs = 45200L,
            trackIndex = 3,
            shuffleEnabled = true,
            repeatMode = RepeatMode.CONTEXT,
            wasPlaying = true,
            preferredDeviceId = "device_999",
            autoResumeOnBoot = true,
            updatedAtMs = 1700000000000L
        )

        store.save(expected)
        assertTrue(backupFile.exists())

        // Simulate fresh process restart reading from same storage.
        val reloaded = PlaybackStateStore(backupFile, kv).load()
        assertEquals(expected, reloaded)
    }

    @Test
    fun load_recoversFromAtomicBackupWhenPrimaryClearedOrCorrupt() {
        val backupFile = File(tempFolder.root, "playback_state.json")
        val kv = FakeKeyValueStore()
        val store = PlaybackStateStore(backupFile, kv)

        val saved = SavedPlaybackState(
            contextUri = "spotify:playlist:123",
            contextName = "Road Trip",
            trackUri = "spotify:track:999",
            trackName = "Highway Star",
            artistName = "Deep Purple",
            positionMs = 91000L,
            shuffleEnabled = false,
            repeatMode = RepeatMode.TRACK,
            autoResumeOnBoot = true
        )
        store.save(saved)

        // Corrupt primary store.
        kv.putStringCommit("saved_playback_state_json", "{broken_json")
        val recoveredFromCorrupt = PlaybackStateStore(backupFile, kv).load()
        assertEquals(saved.trackUri, recoveredFromCorrupt.trackUri)
        assertEquals(saved.positionMs, recoveredFromCorrupt.positionMs)
        assertEquals(RepeatMode.TRACK, recoveredFromCorrupt.repeatMode)

        // Empty primary store.
        kv.clear()
        val recoveredFromEmpty = PlaybackStateStore(backupFile, kv).load()
        assertEquals(saved.contextName, recoveredFromEmpty.contextName)
        assertEquals(true, recoveredFromEmpty.autoResumeOnBoot)
    }
}
