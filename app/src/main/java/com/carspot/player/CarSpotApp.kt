package com.carspot.player

import android.app.Application
import com.carspot.player.api.SpotifyApiClient
import com.carspot.player.auth.SpotifyAuthManager
import com.carspot.player.data.PlaybackStateStore
import com.carspot.player.data.PlaylistCache
import com.carspot.player.data.SharedPrefsKeyValueStore
import com.carspot.player.util.DiagnosticsLog
import com.carspot.player.util.ImageLoader
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

class CarSpotApp : Application() {

    lateinit var diagnostics: DiagnosticsLog
        private set
    lateinit var httpClient: OkHttpClient
        private set
    lateinit var authManager: SpotifyAuthManager
        private set
    lateinit var playbackStateStore: PlaybackStateStore
        private set
    lateinit var playlistCache: PlaylistCache
        private set
    lateinit var apiClient: SpotifyApiClient
        private set
    lateinit var imageLoader: ImageLoader
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this

        diagnostics = DiagnosticsLog(maxEntries = 120)
        diagnostics.add("App", "CarSpot starting (PID=${android.os.Process.myPid()})")

        httpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        authManager = SpotifyAuthManager(this, httpClient, diagnostics)

        val playbackPrefs = getSharedPreferences("carspot_playback_prefs", MODE_PRIVATE)
        playbackStateStore = PlaybackStateStore(
            backupFile = File(filesDir, "playback_state.json"),
            primaryStore = SharedPrefsKeyValueStore(playbackPrefs)
        )

        playlistCache = PlaylistCache(filesDir)
        apiClient = SpotifyApiClient(httpClient, authManager, diagnostics)
        imageLoader = ImageLoader(this, httpClient)
    }

    companion object {
        @Volatile
        lateinit var instance: CarSpotApp
            private set
    }
}
