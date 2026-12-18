package com.carspot.player.api

import com.carspot.player.model.SpotifyDevice
import com.carspot.player.model.SpotifyPlaylist
import com.carspot.player.model.SpotifyTrack
import org.json.JSONArray
import org.json.JSONObject

object SpotifyApiParser {

    fun parseUserProfile(json: String): Pair<String, String> {
        val obj = JSONObject(json)
        val displayName = obj.optString("display_name", "").ifBlank { obj.optString("id", "Spotify User") }
        val product = obj.optString("product", "unknown")
        return displayName to product
    }

    fun parsePlaylistsPage(json: String): Pair<List<SpotifyPlaylist>, String?> {
        val obj = JSONObject(json)
        val items = obj.optJSONArray("items") ?: JSONArray()
        val playlists = buildList {
            for (i in 0 until items.length()) {
                val p = items.optJSONObject(i) ?: continue
                val id = p.optString("id", "")
                val uri = p.optString("uri", "")
                val name = p.optString("name", "")
                if (id.isBlank() || uri.isBlank() || name.isBlank()) continue

                val tracksObj = p.optJSONObject("tracks") ?: p.optJSONObject("items")
                val trackCount = tracksObj?.optInt("total", 0) ?: 0
                val ownerName = p.optJSONObject("owner")?.optString("display_name", "").orEmpty()
                val imageUrl = extractFirstImageUrl(p.optJSONArray("images"))
                add(
                    SpotifyPlaylist(
                        id = id,
                        uri = uri,
                        name = name,
                        trackCount = trackCount,
                        imageUrl = imageUrl,
                        ownerName = ownerName,
                        isLikedSongs = false
                    )
                )
            }
        }
        val next = if (obj.isNull("next")) null else obj.optString("next", "").ifBlank { null }
        return playlists to next
    }

    fun parsePlaylistItemsPage(json: String): Pair<List<SpotifyTrack>, String?> {
        val obj = JSONObject(json)
        val items = obj.optJSONArray("items") ?: JSONArray()
        val tracks = buildList {
            for (i in 0 until items.length()) {
                val entry = items.optJSONObject(i) ?: continue
                if (entry.optBoolean("is_local", false)) continue
                // 2026 Spotify Web API uses "item"; legacy endpoints use "track".
                val trackObj = entry.optJSONObject("item") ?: entry.optJSONObject("track") ?: continue
                parseTrackObject(trackObj)?.let { add(it) }
            }
        }
        val next = if (obj.isNull("next")) null else obj.optString("next", "").ifBlank { null }
        return tracks to next
    }

    fun parseSavedTracksPage(json: String): Pair<List<SpotifyTrack>, String?> {
        val obj = JSONObject(json)
        val items = obj.optJSONArray("items") ?: JSONArray()
        val tracks = buildList {
            for (i in 0 until items.length()) {
                val entry = items.optJSONObject(i) ?: continue
                val trackObj = entry.optJSONObject("track") ?: entry.optJSONObject("item") ?: continue
                parseTrackObject(trackObj)?.let { add(it) }
            }
        }
        val next = if (obj.isNull("next")) null else obj.optString("next", "").ifBlank { null }
        return tracks to next
    }

    fun parseDevices(json: String): List<SpotifyDevice> {
        val obj = JSONObject(json)
        val devicesArr = obj.optJSONArray("devices") ?: JSONArray()
        return buildList {
            for (i in 0 until devicesArr.length()) {
                val d = devicesArr.optJSONObject(i) ?: continue
                val id = d.optString("id", "")
                val name = d.optString("name", "")
                if (id.isBlank() || name.isBlank()) continue
                add(
                    SpotifyDevice(
                        id = id,
                        name = name,
                        type = d.optString("type", "Unknown"),
                        isActive = d.optBoolean("is_active", false),
                        volumePercent = d.optInt("volume_percent", 100)
                    )
                )
            }
        }
    }

    private fun parseTrackObject(trackObj: JSONObject): SpotifyTrack? {
        if (trackObj.optBoolean("is_local", false)) return null
        val type = trackObj.optString("type", "track")
        if (type.isNotBlank() && type != "track") return null

        val id = trackObj.optString("id", "")
        val uri = trackObj.optString("uri", "")
        val name = trackObj.optString("name", "")
        if (id.isBlank() || uri.isBlank() || name.isBlank()) return null

        val artistsArr = trackObj.optJSONArray("artists") ?: JSONArray()
        val artistNames = buildList {
            for (j in 0 until artistsArr.length()) {
                val aName = artistsArr.optJSONObject(j)?.optString("name", "")
                if (!aName.isNullOrBlank()) add(aName)
            }
        }.joinToString(", ").ifBlank { "Unknown Artist" }

        val albumObj = trackObj.optJSONObject("album")
        val albumName = albumObj?.optString("name", "").orEmpty()
        val imageUrl = extractFirstImageUrl(albumObj?.optJSONArray("images"))
        val durationMs = trackObj.optLong("duration_ms", 0L)

        return SpotifyTrack(
            id = id,
            uri = uri,
            name = name,
            artistName = artistNames,
            albumName = albumName,
            imageUrl = imageUrl,
            durationMs = durationMs
        )
    }

    private fun extractFirstImageUrl(images: JSONArray?): String? {
        if (images == null || images.length() == 0) return null
        // Prefer medium image (index 1 if available) to stay lightweight on car hardware.
        val preferred = if (images.length() > 1) images.optJSONObject(1) else images.optJSONObject(0)
        val fallback = images.optJSONObject(0)
        val url = preferred?.optString("url", "")?.ifBlank { null }
            ?: fallback?.optString("url", "")?.ifBlank { null }
        return url
    }
}
