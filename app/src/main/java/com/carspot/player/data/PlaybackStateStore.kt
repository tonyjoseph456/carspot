package com.carspot.player.data

import android.content.SharedPreferences
import com.carspot.player.model.RepeatMode
import com.carspot.player.model.SavedPlaybackState
import org.json.JSONObject
import java.io.File

interface KeyValueStore {
    fun getString(key: String): String?
    fun putStringCommit(key: String, value: String)
}

class SharedPrefsKeyValueStore(private val prefs: SharedPreferences) : KeyValueStore {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putStringCommit(key: String, value: String) {
        prefs.edit().putString(key, value).commit()
    }
}

class PlaybackStateStore(
    private val backupFile: File,
    private val primaryStore: KeyValueStore? = null
) {
    private val lock = Any()

    @Synchronized
    fun save(state: SavedPlaybackState) {
        synchronized(lock) {
            val json = toJson(state).toString()
            primaryStore?.putStringCommit(KEY_STATE_JSON, json)
            AtomicFileStorage.writeStringAtomic(backupFile, json)
        }
    }

    @Synchronized
    fun load(): SavedPlaybackState {
        synchronized(lock) {
            val primaryJson = primaryStore?.getString(KEY_STATE_JSON)
            if (!primaryJson.isNullOrBlank()) {
                parseJson(primaryJson)?.let { return it }
            }
            val backupJson = AtomicFileStorage.readStringSafe(backupFile)
            if (!backupJson.isNullOrBlank()) {
                parseJson(backupJson)?.let { parsed ->
                    // Heal primary store if backup was newer/intact.
                    primaryStore?.putStringCommit(KEY_STATE_JSON, backupJson)
                    return parsed
                }
            }
            return SavedPlaybackState()
        }
    }

    @Synchronized
    fun update(transform: (SavedPlaybackState) -> SavedPlaybackState): SavedPlaybackState {
        val updated = transform(load()).copy(updatedAtMs = System.currentTimeMillis())
        save(updated)
        return updated
    }

    private fun toJson(state: SavedPlaybackState): JSONObject = JSONObject().apply {
        put("contextUri", state.contextUri ?: JSONObject.NULL)
        put("contextName", state.contextName ?: JSONObject.NULL)
        put("trackUri", state.trackUri ?: JSONObject.NULL)
        put("trackName", state.trackName ?: JSONObject.NULL)
        put("artistName", state.artistName ?: JSONObject.NULL)
        put("albumArtUrl", state.albumArtUrl ?: JSONObject.NULL)
        put("durationMs", state.durationMs)
        put("positionMs", state.positionMs)
        put("trackIndex", state.trackIndex)
        put("shuffleEnabled", state.shuffleEnabled)
        put("repeatMode", state.repeatMode.apiValue)
        put("wasPlaying", state.wasPlaying)
        put("preferredDeviceId", state.preferredDeviceId ?: JSONObject.NULL)
        put("autoResumeOnBoot", state.autoResumeOnBoot)
        put("updatedAtMs", state.updatedAtMs)
    }

    private fun parseJson(raw: String): SavedPlaybackState? {
        return try {
            val obj = JSONObject(raw)
            SavedPlaybackState(
                contextUri = obj.optStringOrNull("contextUri"),
                contextName = obj.optStringOrNull("contextName"),
                trackUri = obj.optStringOrNull("trackUri"),
                trackName = obj.optStringOrNull("trackName"),
                artistName = obj.optStringOrNull("artistName"),
                albumArtUrl = obj.optStringOrNull("albumArtUrl"),
                durationMs = obj.optLong("durationMs", 0L),
                positionMs = obj.optLong("positionMs", 0L),
                trackIndex = obj.optInt("trackIndex", 0),
                shuffleEnabled = obj.optBoolean("shuffleEnabled", false),
                repeatMode = RepeatMode.fromString(obj.optStringOrNull("repeatMode")),
                wasPlaying = obj.optBoolean("wasPlaying", false),
                preferredDeviceId = obj.optStringOrNull("preferredDeviceId"),
                autoResumeOnBoot = obj.optBoolean("autoResumeOnBoot", false),
                updatedAtMs = obj.optLong("updatedAtMs", 0L)
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun JSONObject.optStringOrNull(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val value = optString(key, "")
        return value.ifBlank { null }
    }

    companion object {
        private const val KEY_STATE_JSON = "saved_playback_state_json"
    }
}
