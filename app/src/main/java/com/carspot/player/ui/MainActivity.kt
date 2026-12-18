package com.carspot.player.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.carspot.player.CarSpotApp
import com.carspot.player.R
import com.carspot.player.databinding.ActivityMainBinding
import com.carspot.player.model.RepeatMode
import com.carspot.player.model.SpotifyPlaylist
import com.carspot.player.model.SpotifyTrack
import com.carspot.player.player.NativePlayerEngine
import com.carspot.player.service.CarSpotifyService
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val app: CarSpotApp by lazy { application as CarSpotApp }

    private lateinit var playlistAdapter: PlaylistAdapter
    private lateinit var trackAdapter: TrackAdapter

    private var selectedPlaylist: SpotifyPlaylist? = null
    private var currentTracks: List<SpotifyTrack> = emptyList()
    private var isUserSeeking = false

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        requestNotificationPermissionIfNeeded()
        CarSpotifyService.startAction(this, CarSpotifyService.ACTION_ACTIVATE_ENGINE)

        setupRecycler()
        setupControls()
        setupBackNavigation()
        observePlayerState()

        handleAuthIntent(intent)
        loadPlaylists(forceNetwork = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAuthIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (app.authManager.isLoggedIn() && selectedPlaylist == null && playlistAdapter.itemCount == 0) {
            loadPlaylists(forceNetwork = true)
        } else {
            updateAuthPromptVisibility()
        }
    }

    private fun setupRecycler() {
        playlistAdapter = PlaylistAdapter(app.imageLoader) { playlist ->
            openPlaylist(playlist)
        }
        trackAdapter = TrackAdapter(app.imageLoader) { track, index ->
            val playlist = selectedPlaylist
            val uris = if (playlist?.isLikedSongs == true) {
                ArrayList(currentTracks.map { it.uri })
            } else {
                null
            }
            CarSpotifyService.startAction(this, CarSpotifyService.ACTION_PLAY_TRACK) {
                putExtra(CarSpotifyService.EXTRA_CONTEXT_URI, playlist?.uri)
                putExtra(CarSpotifyService.EXTRA_CONTEXT_NAME, playlist?.name)
                putExtra(CarSpotifyService.EXTRA_TRACK_URI, track.uri)
                putExtra(CarSpotifyService.EXTRA_TRACK_NAME, track.name)
                putExtra(CarSpotifyService.EXTRA_ARTIST_NAME, track.artistName)
                putExtra(CarSpotifyService.EXTRA_ALBUM_ART_URL, track.imageUrl)
                putExtra(CarSpotifyService.EXTRA_DURATION_MS, track.durationMs)
                putExtra(CarSpotifyService.EXTRA_TRACK_INDEX, index)
                if (uris != null) {
                    putStringArrayListExtra(CarSpotifyService.EXTRA_TRACK_URIS, uris)
                }
            }
        }

        binding.recyclerLibrary.layoutManager = LinearLayoutManager(this)
        binding.recyclerLibrary.adapter = playlistAdapter
    }

    private fun setupControls() {
        binding.btnPlayPause.setOnClickListener {
            CarSpotifyService.startAction(this, CarSpotifyService.ACTION_PLAY_PAUSE)
        }
        binding.btnNext.setOnClickListener {
            CarSpotifyService.startAction(this, CarSpotifyService.ACTION_NEXT)
        }
        binding.btnPrevious.setOnClickListener {
            CarSpotifyService.startAction(this, CarSpotifyService.ACTION_PREVIOUS)
        }
        binding.btnShuffle.setOnClickListener {
            CarSpotifyService.startAction(this, CarSpotifyService.ACTION_TOGGLE_SHUFFLE)
        }
        binding.btnRepeat.setOnClickListener {
            CarSpotifyService.startAction(this, CarSpotifyService.ACTION_CYCLE_REPEAT)
        }

        binding.btnBack.setOnClickListener { showPlaylistsView() }
        binding.btnRefresh.setOnClickListener {
            val activePlaylist = selectedPlaylist
            if (activePlaylist != null) {
                openPlaylist(activePlaylist, forceNetwork = true)
            } else {
                loadPlaylists(forceNetwork = true)
            }
        }
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.btnOpenSetup.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    binding.tvPositionTime.text = formatTime(progress.toLong())
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = false
                val targetMs = seekBar?.progress?.toLong() ?: 0L
                CarSpotifyService.startAction(this@MainActivity, CarSpotifyService.ACTION_SEEK) {
                    putExtra(CarSpotifyService.EXTRA_POSITION_MS, targetMs)
                }
            }
        })
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (selectedPlaylist != null) {
                    showPlaylistsView()
                } else {
                    finish()
                }
            }
        })
    }

    private fun observePlayerState() {
        lifecycleScope.launch {
            CarSpotifyService.uiState.collect { ui ->
                binding.tvStatusPill.text = when {
                    ui.requiresReauth -> "Re-login needed"
                    !ui.isLoggedIn -> "Setup required"
                    else -> ui.engineStatus.ifBlank { ui.statusMessage }
                }

                val track = ui.currentTrack
                binding.tvTrackTitle.text = track?.name ?: "CarSpot Ready"
                binding.tvTrackArtist.text = track?.artistName?.ifBlank {
                    ui.currentContextName ?: ui.statusMessage
                } ?: ui.statusMessage

                app.imageLoader.load(track?.imageUrl, binding.ivNowPlayingArt, R.drawable.ic_car_music)

                binding.btnPlayPause.setImageResource(
                    if (ui.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
                )

                val duration = ui.durationMs.coerceAtLeast(0L)
                binding.seekBar.max = duration.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                if (!isUserSeeking) {
                    binding.seekBar.progress = ui.positionMs.coerceIn(0L, duration).toInt()
                    binding.tvPositionTime.text = formatTime(ui.positionMs)
                }
                binding.tvDurationTime.text = formatTime(duration)

                val green = ContextCompat.getColor(this@MainActivity, R.color.spotify_green)
                val muted = ContextCompat.getColor(this@MainActivity, R.color.text_secondary)
                binding.btnShuffle.setColorFilter(if (ui.shuffleEnabled) green else muted)
                binding.btnRepeat.setColorFilter(if (ui.repeatMode == RepeatMode.OFF) muted else green)
                binding.btnRepeat.alpha = if (ui.repeatMode == RepeatMode.TRACK) 1.0f else 0.9f

                playlistAdapter.activeContextUri = ui.currentContextUri
                trackAdapter.activeTrackUri = track?.uri

                updateAuthPromptVisibility()
            }
        }
    }

    private fun loadPlaylists(forceNetwork: Boolean) {
        updateAuthPromptVisibility()
        if (!app.authManager.isLoggedIn()) return

        val cached = app.playlistCache.loadPlaylists()
        if (cached.isNotEmpty() && selectedPlaylist == null) {
            playlistAdapter.submitList(cached)
        }
        if (!forceNetwork) return

        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val result = app.apiClient.getAllPlaylists()
            binding.progressBar.visibility = View.GONE
            result.onSuccess { playlists ->
                app.playlistCache.savePlaylists(playlists)
                if (selectedPlaylist == null) {
                    playlistAdapter.submitList(playlists)
                }
            }.onFailure { err ->
                app.diagnostics.add("UI", "Failed refreshing playlists: ${err.message}")
                if (cached.isEmpty()) {
                    Toast.makeText(
                        this@MainActivity,
                        "Could not load playlists: ${err.message}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun openPlaylist(playlist: SpotifyPlaylist, forceNetwork: Boolean = true) {
        selectedPlaylist = playlist
        binding.btnBack.visibility = View.VISIBLE
        binding.tvHeaderTitle.text = playlist.name
        binding.recyclerLibrary.adapter = trackAdapter

        val cachedTracks = app.playlistCache.loadTracks(playlist.id)
        currentTracks = cachedTracks
        trackAdapter.submitList(cachedTracks)

        if (!forceNetwork) return
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val result = app.apiClient.getPlaylistTracks(playlist)
            binding.progressBar.visibility = View.GONE
            result.onSuccess { tracks ->
                app.playlistCache.saveTracks(playlist.id, tracks)
                if (selectedPlaylist?.id == playlist.id) {
                    currentTracks = tracks
                    trackAdapter.submitList(tracks)
                }
            }.onFailure { err ->
                app.diagnostics.add("UI", "Failed loading tracks for ${playlist.name}: ${err.message}")
                if (cachedTracks.isEmpty()) {
                    Toast.makeText(
                        this@MainActivity,
                        "Could not load songs: ${err.message}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun showPlaylistsView() {
        selectedPlaylist = null
        binding.btnBack.visibility = View.GONE
        binding.tvHeaderTitle.text = "Your Playlists"
        binding.recyclerLibrary.adapter = playlistAdapter
        val cached = app.playlistCache.loadPlaylists()
        if (cached.isNotEmpty()) {
            playlistAdapter.submitList(cached)
        }
    }

    private fun updateAuthPromptVisibility() {
        val loggedIn = app.authManager.isLoggedIn()
        val reauth = app.authManager.requiresReauth()
        val compatible = app.authManager.isNativeCompatibleAuth() ||
            NativePlayerEngine.hasCachedCredentialsOnDisk(this)
        val showSetup = !loggedIn || reauth || !compatible
        binding.layoutSetupPrompt.visibility = if (showSetup) View.VISIBLE else View.GONE
        binding.recyclerLibrary.visibility = if (showSetup) View.GONE else View.VISIBLE
        if (reauth || (loggedIn && !compatible)) {
            binding.tvSetupMessage.text =
                "Pair CarSpot with Spotify in Settings to enable standalone native playback."
        } else {
            binding.tvSetupMessage.text =
                "Pair your Spotify Premium account to load playlists and enable steering wheel controls."
        }
    }

    private fun handleAuthIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != "carspot" || data.host != "callback") return

        val error = data.getQueryParameter("error")
        if (!error.isNullOrBlank()) {
            Toast.makeText(this, "Spotify login cancelled: $error", Toast.LENGTH_LONG).show()
            return
        }

        val code = data.getQueryParameter("code") ?: return
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val res = app.authManager.exchangeCodeForToken(code)
            binding.progressBar.visibility = View.GONE
            if (res.isSuccess) {
                app.apiClient.getCurrentUser().onSuccess { (name, product) ->
                    app.authManager.updateUserProfile(name, product)
                }
                CarSpotifyService.startAction(this@MainActivity, CarSpotifyService.ACTION_RECONNECT)
                Toast.makeText(this@MainActivity, "Spotify connected!", Toast.LENGTH_SHORT).show()
                loadPlaylists(forceNetwork = true)
            } else {
                Toast.makeText(
                    this@MainActivity,
                    "Login failed: ${res.exceptionOrNull()?.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L)) / 1000L
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        return String.format(Locale.US, "%d:%02d", mins, secs)
    }
}
