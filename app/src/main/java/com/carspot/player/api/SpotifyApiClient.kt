package com.carspot.player.api

import com.carspot.player.auth.SpotifyAuthManager
import com.carspot.player.model.SpotifyDevice
import com.carspot.player.model.SpotifyPlaylist
import com.carspot.player.model.SpotifyTrack
import com.carspot.player.util.DiagnosticsLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

class SpotifyApiClient(
    private val httpClient: OkHttpClient,
    private val authManager: SpotifyAuthManager,
    private val diagnostics: DiagnosticsLog
) {

    private data class ApiResponse(val code: Int, val body: String)

    private suspend fun executeAuthed(
        buildRequest: () -> Request.Builder
    ): Result<ApiResponse> = withContext(Dispatchers.IO) {
        var token = authManager.getValidAccessToken(forceRefresh = false)
            ?: return@withContext Result.failure(IOException("No valid Spotify access token (offline or logged out)"))

        for (attempt in 0..2) {
            val req = buildRequest()
                .header("Authorization", "Bearer $token")
                .build()
            var retryAfterMs: Long? = null
            var shouldRefresh = false
            try {
                val result = httpClient.newCall(req).execute().use { resp ->
                    val respBody = resp.body?.string().orEmpty()
                    when {
                        resp.code == 401 && attempt == 0 -> {
                            shouldRefresh = true
                            null
                        }
                        resp.code == 429 && attempt < 2 -> {
                            val retryAfterSec = resp.header("Retry-After")?.toLongOrNull() ?: 1L
                            retryAfterMs = (retryAfterSec * 1000L).coerceIn(500L, 3000L)
                            null
                        }
                        else -> ApiResponse(resp.code, respBody)
                    }
                }
                if (result != null) {
                    return@withContext Result.success(result)
                }
                if (shouldRefresh) {
                    diagnostics.add("API", "HTTP 401 received; refreshing access token")
                    token = authManager.getValidAccessToken(forceRefresh = true)
                        ?: return@withContext Result.failure(IOException("Token refresh failed after 401"))
                } else if (retryAfterMs != null) {
                    val waitMs = retryAfterMs!!
                    diagnostics.add("API", "HTTP 429 rate limited; retrying in ${waitMs}ms")
                    delay(waitMs)
                }
            } catch (e: IOException) {
                return@withContext Result.failure(e)
            }
        }
        Result.failure(IOException("Spotify API request exhausted retries"))
    }

    suspend fun getCurrentUser(): Result<Pair<String, String>> {
        val resp = executeAuthed {
            Request.Builder().url("$BASE_URL/me").get()
        }.getOrElse { return Result.failure(it) }

        if (resp.code !in 200..299) {
            return Result.failure(IOException("GET /me failed (${resp.code}): ${resp.body}"))
        }
        return Result.success(SpotifyApiParser.parseUserProfile(resp.body))
    }

    suspend fun getAllPlaylists(): Result<List<SpotifyPlaylist>> {
        val results = mutableListOf(
            SpotifyPlaylist(
                id = LIKED_SONGS_ID,
                uri = LIKED_SONGS_URI,
                name = "Liked Songs",
                trackCount = 0,
                imageUrl = null,
                ownerName = "Your Library",
                isLikedSongs = true
            )
        )

        var nextUrl: String? = "$BASE_URL/me/playlists?limit=50"
        var pageCount = 0
        while (nextUrl != null && pageCount < 20) {
            val urlToFetch = nextUrl
            val resp = executeAuthed {
                Request.Builder().url(urlToFetch).get()
            }.getOrElse { return Result.failure(it) }

            if (resp.code !in 200..299) {
                return Result.failure(IOException("GET playlists failed (${resp.code}): ${resp.body}"))
            }
            val (pageItems, next) = SpotifyApiParser.parsePlaylistsPage(resp.body)
            results.addAll(pageItems)
            nextUrl = next
            pageCount++
        }
        return Result.success(results)
    }

    suspend fun getPlaylistTracks(playlist: SpotifyPlaylist): Result<List<SpotifyTrack>> {
        if (playlist.isLikedSongs) {
            return getLikedTracks()
        }
        val itemsResult = fetchPlaylistTrackPages("$BASE_URL/playlists/${playlist.id}/items?limit=50")
        if (itemsResult.isSuccess) return itemsResult

        val error = itemsResult.exceptionOrNull()
        if (error is HttpStatusException && error.code == 404) {
            diagnostics.add("API", "Playlist /items returned 404; falling back to /tracks")
            return fetchPlaylistTrackPages("$BASE_URL/playlists/${playlist.id}/tracks?limit=50")
        }
        return itemsResult
    }

    private suspend fun fetchPlaylistTrackPages(initialUrl: String): Result<List<SpotifyTrack>> {
        val tracks = mutableListOf<SpotifyTrack>()
        var nextUrl: String? = initialUrl
        var page = 0
        while (nextUrl != null && page < 10) {
            val urlToFetch = nextUrl
            val resp = executeAuthed {
                Request.Builder().url(urlToFetch).get()
            }.getOrElse { return Result.failure(it) }

            if (resp.code !in 200..299) {
                return Result.failure(HttpStatusException(resp.code, resp.body))
            }
            val (pageTracks, next) = SpotifyApiParser.parsePlaylistItemsPage(resp.body)
            tracks.addAll(pageTracks)
            nextUrl = next
            page++
        }
        return Result.success(tracks)
    }

    private suspend fun getLikedTracks(): Result<List<SpotifyTrack>> {
        val tracks = mutableListOf<SpotifyTrack>()
        var nextUrl: String? = "$BASE_URL/me/tracks?limit=50"
        var page = 0
        while (nextUrl != null && page < 10) {
            val urlToFetch = nextUrl
            val resp = executeAuthed {
                Request.Builder().url(urlToFetch).get()
            }.getOrElse { return Result.failure(it) }

            if (resp.code !in 200..299) {
                return Result.failure(HttpStatusException(resp.code, resp.body))
            }
            val (pageTracks, next) = SpotifyApiParser.parseSavedTracksPage(resp.body)
            tracks.addAll(pageTracks)
            nextUrl = next
            page++
        }
        return Result.success(tracks)
    }

    suspend fun getDevices(): Result<List<SpotifyDevice>> {
        val resp = executeAuthed {
            Request.Builder().url("$BASE_URL/me/player/devices").get()
        }.getOrElse { return Result.failure(it) }

        if (resp.code !in 200..299) {
            return Result.failure(HttpStatusException(resp.code, resp.body))
        }
        return Result.success(SpotifyApiParser.parseDevices(resp.body))
    }

    suspend fun startPlayback(
        deviceId: String?,
        contextUri: String?,
        trackUris: List<String>?,
        offsetTrackUri: String?,
        positionMs: Long
    ): Result<Unit> {
        val payload = JSONObject().apply {
            if (!trackUris.isNullOrEmpty()) {
                put("uris", JSONArray(trackUris))
                if (!offsetTrackUri.isNullOrBlank()) {
                    put("offset", JSONObject().put("uri", offsetTrackUri))
                }
            } else if (!contextUri.isNullOrBlank()) {
                put("context_uri", contextUri)
                if (!offsetTrackUri.isNullOrBlank()) {
                    put("offset", JSONObject().put("uri", offsetTrackUri))
                }
            } else if (!offsetTrackUri.isNullOrBlank()) {
                put("uris", JSONArray(listOf(offsetTrackUri)))
            }
            if (positionMs > 0L) {
                put("position_ms", positionMs)
            }
        }

        val url = buildDeviceUrl("$BASE_URL/me/player/play", deviceId)
        val resp = executeAuthed {
            Request.Builder()
                .url(url)
                .put(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
        }.getOrElse { return Result.failure(it) }

        return if (resp.code in 200..299) {
            Result.success(Unit)
        } else {
            Result.failure(HttpStatusException(resp.code, resp.body))
        }
    }

    suspend fun transferPlayback(deviceId: String, play: Boolean): Result<Unit> {
        val payload = JSONObject()
            .put("device_ids", JSONArray(listOf(deviceId)))
            .put("play", play)
        val resp = executeAuthed {
            Request.Builder()
                .url("$BASE_URL/me/player")
                .put(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
        }.getOrElse { return Result.failure(it) }

        return if (resp.code in 200..299) Result.success(Unit)
        else Result.failure(HttpStatusException(resp.code, resp.body))
    }

    suspend fun pause(deviceId: String?): Result<Unit> =
        emptyPut("$BASE_URL/me/player/pause", deviceId)

    suspend fun next(deviceId: String?): Result<Unit> =
        emptyPost("$BASE_URL/me/player/next", deviceId)

    suspend fun previous(deviceId: String?): Result<Unit> =
        emptyPost("$BASE_URL/me/player/previous", deviceId)

    suspend fun seek(positionMs: Long, deviceId: String?): Result<Unit> {
        val base = "$BASE_URL/me/player/seek?position_ms=${positionMs.coerceAtLeast(0L)}"
        val url = if (deviceId.isNullOrBlank()) base else "$base&device_id=${encode(deviceId)}"
        val resp = executeAuthed {
            Request.Builder().url(url).put(EMPTY_BODY)
        }.getOrElse { return Result.failure(it) }
        return if (resp.code in 200..299) Result.success(Unit)
        else Result.failure(HttpStatusException(resp.code, resp.body))
    }

    suspend fun setShuffle(enabled: Boolean, deviceId: String?): Result<Unit> {
        val base = "$BASE_URL/me/player/shuffle?state=$enabled"
        val url = if (deviceId.isNullOrBlank()) base else "$base&device_id=${encode(deviceId)}"
        val resp = executeAuthed {
            Request.Builder().url(url).put(EMPTY_BODY)
        }.getOrElse { return Result.failure(it) }
        return if (resp.code in 200..299) Result.success(Unit)
        else Result.failure(HttpStatusException(resp.code, resp.body))
    }

    suspend fun setRepeat(modeApiValue: String, deviceId: String?): Result<Unit> {
        val base = "$BASE_URL/me/player/repeat?state=${encode(modeApiValue)}"
        val url = if (deviceId.isNullOrBlank()) base else "$base&device_id=${encode(deviceId)}"
        val resp = executeAuthed {
            Request.Builder().url(url).put(EMPTY_BODY)
        }.getOrElse { return Result.failure(it) }
        return if (resp.code in 200..299) Result.success(Unit)
        else Result.failure(HttpStatusException(resp.code, resp.body))
    }

    private suspend fun emptyPut(baseUrl: String, deviceId: String?): Result<Unit> {
        val resp = executeAuthed {
            Request.Builder().url(buildDeviceUrl(baseUrl, deviceId)).put(EMPTY_BODY)
        }.getOrElse { return Result.failure(it) }
        return if (resp.code in 200..299) Result.success(Unit)
        else Result.failure(HttpStatusException(resp.code, resp.body))
    }

    private suspend fun emptyPost(baseUrl: String, deviceId: String?): Result<Unit> {
        val resp = executeAuthed {
            Request.Builder().url(buildDeviceUrl(baseUrl, deviceId)).post(EMPTY_BODY)
        }.getOrElse { return Result.failure(it) }
        return if (resp.code in 200..299) Result.success(Unit)
        else Result.failure(HttpStatusException(resp.code, resp.body))
    }

    private fun buildDeviceUrl(baseUrl: String, deviceId: String?): String {
        return if (deviceId.isNullOrBlank()) baseUrl
        else "$baseUrl?device_id=${encode(deviceId)}"
    }

    private fun encode(v: String): String = URLEncoder.encode(v, "UTF-8")

    class HttpStatusException(val code: Int, val responseBody: String) :
        IOException("HTTP $code: $responseBody")

    companion object {
        const val LIKED_SONGS_ID = "__liked_songs__"
        const val LIKED_SONGS_URI = "carspot:collection:tracks"
        private const val BASE_URL = "https://api.spotify.com/v1"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val EMPTY_BODY = ByteArray(0).toRequestBody(null)
    }
}
