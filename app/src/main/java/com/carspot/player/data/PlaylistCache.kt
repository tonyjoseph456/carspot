package com.carspot.player.data

import com.carspot.player.model.SpotifyPlaylist
import com.carspot.player.model.SpotifyTrack
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class PlaylistCache(private val filesDir: File) {

    private val playlistsFile: File
        get() = File(filesDir, "cache_playlists.json")

    private fun tracksFile(playlistId: String): File {
        val safeId = playlistId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(filesDir, "cache_tracks_$safeId.json")
    }

    fun savePlaylists(playlists: List<SpotifyPlaylist>) {
        val array = JSONArray()
        playlists.forEach { p ->
            array.put(JSONObject().apply {
                put("id", p.id)
                put("uri", p.uri)
                put("name", p.name)
                put("trackCount", p.trackCount)
                put("imageUrl", p.imageUrl ?: JSONObject.NULL)
                put("ownerName", p.ownerName)
                put("isLikedSongs", p.isLikedSongs)
            })
        }
        AtomicFileStorage.writeStringAtomic(playlistsFile, array.toString())
    }

    fun loadPlaylists(): List<SpotifyPlaylist> {
        val raw = AtomicFileStorage.readStringSafe(playlistsFile) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    add(
                        SpotifyPlaylist(
                            id = obj.getString("id"),
                            uri = obj.getString("uri"),
                            name = obj.getString("name"),
                            trackCount = obj.optInt("trackCount", 0),
                            imageUrl = if (obj.isNull("imageUrl")) null else obj.optString("imageUrl").ifBlank { null },
                            ownerName = obj.optString("ownerName", ""),
                            isLikedSongs = obj.optBoolean("isLikedSongs", false)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveTracks(playlistId: String, tracks: List<SpotifyTrack>) {
        val array = JSONArray()
        tracks.forEach { t ->
            array.put(JSONObject().apply {
                put("id", t.id)
                put("uri", t.uri)
                put("name", t.name)
                put("artistName", t.artistName)
                put("albumName", t.albumName)
                put("imageUrl", t.imageUrl ?: JSONObject.NULL)
                put("durationMs", t.durationMs)
            })
        }
        AtomicFileStorage.writeStringAtomic(tracksFile(playlistId), array.toString())
    }

    fun loadTracks(playlistId: String): List<SpotifyTrack> {
        val raw = AtomicFileStorage.readStringSafe(tracksFile(playlistId)) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    add(
                        SpotifyTrack(
                            id = obj.getString("id"),
                            uri = obj.getString("uri"),
                            name = obj.getString("name"),
                            artistName = obj.optString("artistName", ""),
                            albumName = obj.optString("albumName", ""),
                            imageUrl = if (obj.isNull("imageUrl")) null else obj.optString("imageUrl").ifBlank { null },
                            durationMs = obj.optLong("durationMs", 0L)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun findCachedTrackUrisByContextUri(contextUri: String?): List<String> {
        if (contextUri.isNullOrBlank()) return emptyList()
        val playlists = loadPlaylists()
        val match = playlists.firstOrNull { it.uri == contextUri } ?: return emptyList()
        return loadTracks(match.id).map { it.uri }
    }

    fun clear() {
        AtomicFileStorage.deleteSafe(playlistsFile)
        filesDir.listFiles { _, name -> name.startsWith("cache_tracks_") }?.forEach {
            AtomicFileStorage.deleteSafe(it)
        }
    }
}
