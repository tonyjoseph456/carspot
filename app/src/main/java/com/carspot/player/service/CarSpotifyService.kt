package com.carspot.player.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioTrack
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import androidx.media.session.MediaButtonReceiver
import com.carspot.player.CarSpotApp
import com.carspot.player.R
import com.carspot.player.api.SpotifyApiClient
import com.carspot.player.model.PlayerUiState
import com.carspot.player.model.RepeatMode
import com.carspot.player.model.SavedPlaybackState
import com.carspot.player.model.SpotifyTrack
import com.carspot.player.player.NativePlayerEngine
import com.carspot.player.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class CarSpotifyService : Service() {

    private val app: CarSpotApp by lazy { application as CarSpotApp }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var mediaSession: MediaSessionCompat
    private lateinit var audioManager: AudioManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var connectivityManager: ConnectivityManager
    private lateinit var nativeEngine: NativePlayerEngine

    private var wakeLock: PowerManager.WakeLock? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var resumeAfterFocusGain = false

    private var positionTickerJob: Job? = null
    private var reconnectJob: Job? = null
    private var saveTickCounter = 0

    @Volatile
    private var isShuttingDown = false

    @Volatile
    private var isColdBootSession = false

    @Volatile
    private var pendingPlayOnReady = false

    @Volatile
    private var hasActiveEnginePlayback = false

    @Volatile
    private var currentAlbumArtBitmap: Bitmap? = null

    private data class PendingTrackRequest(
        val contextUri: String?,
        val contextName: String?,
        val track: SpotifyTrack,
        val trackIndex: Int,
        val explicitTrackUris: List<String>?
    )

    @Volatile
    private var pendingTrackRequest: PendingTrackRequest? = null

    @Volatile
    private var autoReconnectRetryCount = 0

    private var consecutivePlaybackErrors = 0
    private var lastPlaybackErrorMs = 0L

    private var lastLoadedArtUrl: String? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val shutdownReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SHUTDOWN ||
                intent?.action == "android.intent.action.QUICKBOOT_POWEROFF"
            ) {
                app.diagnostics.add("Service", "Shutdown broadcast received; flushing playback state")
                persistCurrentState(wasPlayingOverride = false)
            }
        }
    }

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                resumeAfterFocusGain = false
                handlePauseRequest()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasAudioFocus = false
                if (_uiState.value.isPlaying) {
                    resumeAfterFocusGain = true
                    handlePauseRequest()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                nativeEngine.setVolume(0.25f)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                nativeEngine.setVolume(1.0f)
                if (resumeAfterFocusGain) {
                    resumeAfterFocusGain = false
                    handlePlayRequest()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        app.diagnostics.add("Service", "CarSpotifyService onCreate")

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        createNotificationChannel()
        initMediaSession()
        initNativeEngine()
        registerShutdownReceiver()
        registerNetworkObserver()

        val saved = app.playbackStateStore.load()
        restoreUiFromSaved(saved)

        startForegroundWithNotification()
        primeMediaButtonPriority()
        ensureConnectedAndInitialized()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundWithNotification()

        if (intent != null && intent.action == Intent.ACTION_MEDIA_BUTTON) {
            MediaButtonReceiver.handleIntent(mediaSession, intent)
            return START_STICKY
        }

        when (intent?.action) {
            ACTION_BOOT_INIT -> {
                isColdBootSession = true
                app.diagnostics.add("Service", "ACTION_BOOT_INIT received")
                primeMediaButtonPriority()
                ensureConnectedAndInitialized()
                val saved = app.playbackStateStore.load()
                if (saved.autoResumeOnBoot && saved.trackUri != null) {
                    pendingPlayOnReady = true
                    updateStatus("Booting… will auto-resume ${saved.trackName ?: "music"}")
                }
            }
            ACTION_PLAY_PAUSE -> handlePlayPauseToggle()
            ACTION_PLAY_TRACK -> {
                val contextUri = intent.getStringExtra(EXTRA_CONTEXT_URI)
                val contextName = intent.getStringExtra(EXTRA_CONTEXT_NAME)
                val trackUri = intent.getStringExtra(EXTRA_TRACK_URI)
                val trackName = intent.getStringExtra(EXTRA_TRACK_NAME)
                val artistName = intent.getStringExtra(EXTRA_ARTIST_NAME)
                val albumArtUrl = intent.getStringExtra(EXTRA_ALBUM_ART_URL)
                val durationMs = intent.getLongExtra(EXTRA_DURATION_MS, 0L)
                val trackIndex = intent.getIntExtra(EXTRA_TRACK_INDEX, 0)
                val trackUris = intent.getStringArrayListExtra(EXTRA_TRACK_URIS)
                if (!trackUri.isNullOrBlank()) {
                    playSpecificTrack(
                        contextUri = contextUri,
                        contextName = contextName,
                        track = SpotifyTrack(
                            id = trackUri,
                            uri = trackUri,
                            name = trackName ?: "Unknown Track",
                            artistName = artistName ?: "",
                            albumName = "",
                            imageUrl = albumArtUrl,
                            durationMs = durationMs
                        ),
                        trackIndex = trackIndex,
                        explicitTrackUris = trackUris
                    )
                }
            }
            ACTION_NEXT -> handleNext()
            ACTION_PREVIOUS -> handlePrevious()
            ACTION_SEEK -> {
                val pos = intent.getLongExtra(EXTRA_POSITION_MS, 0L)
                handleSeek(pos)
            }
            ACTION_TOGGLE_SHUFFLE -> handleToggleShuffle()
            ACTION_CYCLE_REPEAT -> handleCycleRepeat()
            ACTION_RECONNECT -> {
                app.diagnostics.add("Service", "Manual reconnect requested")
                reconnectJob?.cancel()
                hasActiveEnginePlayback = false
                consecutivePlaybackErrors = 0
                autoReconnectRetryCount = 0
                if (usingBuiltInDevice()) {
                    _uiState.value = _uiState.value.copy(activeDeviceId = null)
                }
                ensureConnectedAndInitialized(forceReconnect = true)
            }
            ACTION_ACTIVATE_ENGINE -> {
                ensureConnectedAndInitialized()
            }
            ACTION_LOGOUT -> {
                app.diagnostics.add("Service", "Logout requested — clearing native session")
                reconnectJob?.cancel()
                pendingPlayOnReady = false
                pendingTrackRequest = null
                hasActiveEnginePlayback = false
                stopPositionTicker()
                releaseWakeLock()
                nativeEngine.destroy(clearCredentials = true)
                _uiState.value = _uiState.value.copy(
                    isLoggedIn = false,
                    requiresReauth = false,
                    isConnected = false,
                    isPlaying = false,
                    isLoading = false,
                    activeDeviceId = null,
                    engineStatus = "Signed out",
                    statusMessage = "Not paired"
                )
                updateMediaSessionState(false, _uiState.value.positionMs)
                refreshNotification()
            }
            ACTION_STOP_SERVICE -> {
                persistCurrentState(wasPlayingOverride = false)
                stopSelf()
            }
            else -> {
                ensureConnectedAndInitialized()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        app.diagnostics.add("Service", "CarSpotifyService onDestroy")
        isShuttingDown = true
        reconnectJob?.cancel()
        persistCurrentState(wasPlayingOverride = false)
        positionTickerJob?.cancel()
        runCatching { unregisterReceiver(shutdownReceiver) }
        networkCallback?.let { runCatching { connectivityManager.unregisterNetworkCallback(it) } }
        abandonAudioFocus()
        releaseWakeLock()
        mediaSession.isActive = false
        mediaSession.release()
        nativeEngine.destroy(clearCredentials = false)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun initMediaSession() {
        val mediaButtonReceiverComponent = ComponentName(this, MediaButtonReceiver::class.java)
        val mediaButtonIntent = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
            component = mediaButtonReceiverComponent
        }
        val mediaButtonPendingIntent = PendingIntent.getBroadcast(
            this,
            0,
            mediaButtonIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        mediaSession = MediaSessionCompat(
            this,
            "CarSpotMediaSession",
            mediaButtonReceiverComponent,
            mediaButtonPendingIntent
        ).apply {
            setFlags(
                MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS
            )
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    app.diagnostics.add("MediaKey", "MediaSession.onPlay()")
                    handlePlayRequest()
                }

                override fun onPause() {
                    app.diagnostics.add("MediaKey", "MediaSession.onPause()")
                    handlePauseRequest()
                }

                override fun onSkipToNext() {
                    app.diagnostics.add("MediaKey", "MediaSession.onSkipToNext()")
                    handleNext()
                }

                override fun onSkipToPrevious() {
                    app.diagnostics.add("MediaKey", "MediaSession.onSkipToPrevious()")
                    handlePrevious()
                }

                override fun onSeekTo(pos: Long) {
                    handleSeek(pos)
                }

                override fun onMediaButtonEvent(mediaButtonEvent: Intent?): Boolean {
                    val keyEvent: KeyEvent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        mediaButtonEvent?.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        mediaButtonEvent?.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }
                    if (keyEvent != null && keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) {
                        app.diagnostics.add("MediaKey", "Steering/Hardware keyCode=${keyEvent.keyCode}")
                        when (keyEvent.keyCode) {
                            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                                handlePlayRequest()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                                handlePauseRequest()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                            KeyEvent.KEYCODE_HEADSETHOOK -> {
                                handlePlayPauseToggle()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                                handleNext()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                                handlePrevious()
                                return true
                            }
                        }
                    }
                    return super.onMediaButtonEvent(mediaButtonEvent)
                }
            })
            isActive = true
        }
    }

    private fun initNativeEngine() {
        nativeEngine = NativePlayerEngine(
            context = this,
            diagnostics = app.diagnostics,
            onReadyCallback = { deviceId, userName ->
                serviceScope.launch {
                    reconnectJob?.cancel()
                    autoReconnectRetryCount = 0
                    val saved = app.playbackStateStore.load()
                    val useBuiltIn = saved.preferredDeviceId.isNullOrBlank()
                    val activeName = if (useBuiltIn) "CarSpot Native" else _uiState.value.activeDeviceName
                    _uiState.value = _uiState.value.copy(
                        isLoggedIn = true,
                        requiresReauth = false,
                        isConnected = true,
                        engineStatus = "Native player ready${if (userName.isNotBlank()) " ($userName)" else ""}",
                        activeDeviceId = if (useBuiltIn) deviceId else saved.preferredDeviceId,
                        activeDeviceName = activeName
                    )
                    val queuedTrack = pendingTrackRequest
                    val shouldAutoResume = pendingPlayOnReady ||
                        (isColdBootSession && saved.autoResumeOnBoot && !saved.trackUri.isNullOrBlank())
                    if (queuedTrack != null) {
                        pendingTrackRequest = null
                        pendingPlayOnReady = false
                        isColdBootSession = false
                        delay(150L)
                        playSpecificTrack(
                            contextUri = queuedTrack.contextUri,
                            contextName = queuedTrack.contextName,
                            track = queuedTrack.track,
                            trackIndex = queuedTrack.trackIndex,
                            explicitTrackUris = queuedTrack.explicitTrackUris
                        )
                    } else if (shouldAutoResume) {
                        pendingPlayOnReady = false
                        isColdBootSession = false
                        delay(150L)
                        resumeSavedPlayback()
                    } else {
                        updateStatus("Ready")
                    }
                }
            },
            onDisconnectedCallback = { reason ->
                serviceScope.launch {
                    hasActiveEnginePlayback = false
                    stopPositionTicker()
                    releaseWakeLock()
                    val useBuiltIn = usingBuiltInDevice()
                    _uiState.value = _uiState.value.copy(
                        isPlaying = false,
                        isConnected = false,
                        activeDeviceId = if (useBuiltIn) null else _uiState.value.activeDeviceId,
                        engineStatus = "Native player disconnected ($reason)"
                    )
                    updateMediaSessionState(false, _uiState.value.positionMs)
                    refreshNotification()
                    scheduleAutoReconnectIfNeeded()
                }
            },
            onPlaybackUpdateCallback = { snapshot ->
                serviceScope.launch {
                    hasActiveEnginePlayback = true
                    if (snapshot.isPlaying && snapshot.positionMs > 1500L) {
                        consecutivePlaybackErrors = 0
                    }
                    val prev = _uiState.value
                    val resolvedTrack = snapshot.track ?: prev.currentTrack
                    val resolvedDuration = if (snapshot.durationMs > 0L) snapshot.durationMs else prev.durationMs

                    _uiState.value = prev.copy(
                        isPlaying = snapshot.isPlaying,
                        isLoading = false,
                        currentTrack = resolvedTrack,
                        positionMs = snapshot.positionMs,
                        durationMs = resolvedDuration,
                        shuffleEnabled = snapshot.shuffleEnabled,
                        repeatMode = snapshot.repeatMode,
                        statusMessage = if (snapshot.isPlaying) "Playing" else "Paused"
                    )

                    if (snapshot.isPlaying) {
                        acquireWakeLock()
                        startPositionTicker()
                    } else {
                        stopPositionTicker()
                        releaseWakeLock()
                    }

                    updateMediaSessionState(snapshot.isPlaying, snapshot.positionMs)
                    updateMediaMetadataIfNeeded(resolvedTrack, resolvedDuration)
                    persistCurrentState(wasPlayingOverride = snapshot.isPlaying)
                    refreshNotification()
                }
            },
            onErrorCallback = { type, message ->
                serviceScope.launch {
                    if (type in setOf("auth_required", "authentication_error", "connect_error", "native_load_error")) {
                        hasActiveEnginePlayback = false
                        stopPositionTicker()
                        releaseWakeLock()
                    }
                    if (type == "unavailable") {
                        val now = System.currentTimeMillis()
                        if (now - lastPlaybackErrorMs > 12_000L) {
                            consecutivePlaybackErrors = 0
                        }
                        lastPlaybackErrorMs = now
                        consecutivePlaybackErrors++
                        _uiState.value = _uiState.value.copy(
                            isLoading = false,
                            engineStatus = message,
                            statusMessage = message
                        )
                        if (consecutivePlaybackErrors >= 2) {
                            nativeEngine.pause()
                            stopPositionTicker()
                            releaseWakeLock()
                            _uiState.value = _uiState.value.copy(isPlaying = false)
                            updateMediaSessionState(false, _uiState.value.positionMs)
                        }
                        refreshNotification()
                        return@launch
                    }

                    val needsPairing = type == "auth_required" || type == "authentication_error"
                    _uiState.value = _uiState.value.copy(
                        isLoading = false,
                        isPlaying = false,
                        isConnected = !needsPairing && _uiState.value.isConnected,
                        requiresReauth = needsPairing || _uiState.value.requiresReauth,
                        engineStatus = if (needsPairing) "Spotify pairing required — open Settings" else "$type: $message",
                        statusMessage = message
                    )
                    updateMediaSessionState(false, _uiState.value.positionMs)
                    refreshNotification()
                }
            }
        )
    }

    private fun scheduleAutoReconnectIfNeeded() {
        if (isShuttingDown || !usingBuiltInDevice() || !isNetworkAvailable()) return
        val hasCreds = nativeEngine.hasCachedCredentials() || app.authManager.isNativeCompatibleAuth()
        if (!hasCreds || reconnectJob?.isActive == true) return
        if (autoReconnectRetryCount >= 3) return

        val backoffMs = when (autoReconnectRetryCount) {
            0 -> 2_000L
            1 -> 5_000L
            else -> 10_000L
        }
        autoReconnectRetryCount++
        app.diagnostics.add("Service", "Scheduling native reconnect #$autoReconnectRetryCount in ${backoffMs}ms")
        reconnectJob = serviceScope.launch {
            delay(backoffMs)
            ensureConnectedAndInitialized(forceReconnect = true)
        }
    }

    private fun ensureConnectedAndInitialized(forceReconnect: Boolean = false) {
        val hasCachedCreds = nativeEngine.hasCachedCredentials()
        val compatibleOAuth = app.authManager.isNativeCompatibleAuth()
        val loggedIn = app.authManager.isLoggedIn() || hasCachedCreds
        val requiresReauth = app.authManager.requiresReauth() ||
            (app.authManager.isLoggedIn() && !compatibleOAuth && !hasCachedCreds)

        _uiState.value = _uiState.value.copy(
            isLoggedIn = loggedIn,
            requiresReauth = requiresReauth
        )
        if (!loggedIn) {
            _uiState.value = _uiState.value.copy(
                engineStatus = "Pair with Spotify in Settings",
                statusMessage = "Not paired"
            )
            refreshNotification()
            return
        }
        if (requiresReauth && !hasCachedCreds) {
            _uiState.value = _uiState.value.copy(
                engineStatus = "Pair with Spotify in Settings for native audio",
                statusMessage = "Pairing required"
            )
            refreshNotification()
            return
        }

        serviceScope.launch {
            if (!isNetworkAvailable()) {
                _uiState.value = _uiState.value.copy(
                    isConnected = false,
                    engineStatus = "Waiting for network…",
                    statusMessage = "Offline — saved state ready"
                )
                refreshNotification()
                return@launch
            }

            val token = if (compatibleOAuth && !app.authManager.requiresReauth()) {
                app.authManager.getValidAccessToken(forceRefresh = false)
            } else {
                null
            }
            if (token == null && !hasCachedCreds) {
                val reauth = app.authManager.requiresReauth()
                _uiState.value = _uiState.value.copy(
                    requiresReauth = reauth,
                    engineStatus = if (reauth) "Spotify pairing expired — open Settings" else "Retrying token refresh…",
                    statusMessage = if (reauth) "Re-pairing required" else "Connecting…"
                )
                refreshNotification()
                return@launch
            }

            nativeEngine.initialize(forceReconnect = forceReconnect, accessToken = token)
        }
    }

    private fun handlePlayPauseToggle() {
        if (_uiState.value.isPlaying) {
            handlePauseRequest()
        } else {
            handlePlayRequest()
        }
    }

    private fun handlePlayRequest() {
        isColdBootSession = false
        val hasAccess = nativeEngine.hasCachedCredentials() || app.authManager.isNativeCompatibleAuth() ||
            (!usingBuiltInDevice() && app.authManager.isLoggedIn())
        if (!hasAccess) {
            updateStatus("Open CarSpot Settings to pair Spotify")
            return
        }

        requestAudioFocus()

        if (hasActiveEnginePlayback && usingBuiltInDevice()) {
            app.diagnostics.add("Player", "Resuming active native librespot session")
            if (nativeEngine.play()) {
                return
            }
        }

        val targetDevice = resolveTargetDeviceId()
        if (targetDevice.isNullOrBlank()) {
            pendingPlayOnReady = true
            updateStatus("Connecting native player… will auto-resume")
            ensureConnectedAndInitialized()
            return
        }

        resumeSavedPlayback()
    }

    private fun handlePauseRequest() {
        pendingPlayOnReady = false
        isColdBootSession = false
        if (usingBuiltInDevice()) {
            nativeEngine.pause()
            _uiState.value = _uiState.value.copy(isPlaying = false, statusMessage = "Paused")
            stopPositionTicker()
            releaseWakeLock()
            updateMediaSessionState(false, _uiState.value.positionMs)
            persistCurrentState(wasPlayingOverride = false)
            refreshNotification()
            return
        }

        val targetDevice = resolveTargetDeviceId()
        serviceScope.launch {
            app.apiClient.pause(targetDevice)
            _uiState.value = _uiState.value.copy(isPlaying = false, statusMessage = "Paused")
            stopPositionTicker()
            releaseWakeLock()
            updateMediaSessionState(false, _uiState.value.positionMs)
            persistCurrentState(wasPlayingOverride = false)
            refreshNotification()
        }
    }

    private fun handleNext() {
        isColdBootSession = false
        requestAudioFocus()
        if (usingBuiltInDevice()) {
            if (hasActiveEnginePlayback && nativeEngine.nextTrack()) {
                return
            }
            resumeSavedPlayback()
        } else {
            if (!app.authManager.isLoggedIn()) return
            serviceScope.launch {
                val res = app.apiClient.next(resolveTargetDeviceId())
                if (res.isFailure) {
                    updateStatus("Next failed: ${res.exceptionOrNull()?.message}")
                }
            }
        }
    }

    private fun handlePrevious() {
        isColdBootSession = false
        requestAudioFocus()
        if (usingBuiltInDevice()) {
            if (hasActiveEnginePlayback && nativeEngine.previousTrack()) {
                return
            }
            resumeSavedPlayback()
        } else {
            if (!app.authManager.isLoggedIn()) return
            serviceScope.launch {
                val res = app.apiClient.previous(resolveTargetDeviceId())
                if (res.isFailure) {
                    updateStatus("Prev failed: ${res.exceptionOrNull()?.message}")
                }
            }
        }
    }

    private fun handleSeek(positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        _uiState.value = _uiState.value.copy(positionMs = clamped)
        updateMediaSessionState(_uiState.value.isPlaying, clamped)
        persistCurrentState()
        if (usingBuiltInDevice()) {
            nativeEngine.seek(clamped)
        } else {
            serviceScope.launch {
                app.apiClient.seek(clamped, resolveTargetDeviceId())
            }
        }
    }

    private fun handleToggleShuffle() {
        val nextShuffle = !_uiState.value.shuffleEnabled
        _uiState.value = _uiState.value.copy(shuffleEnabled = nextShuffle)
        persistCurrentState()
        if (usingBuiltInDevice()) {
            nativeEngine.setShuffle(nextShuffle)
        } else {
            serviceScope.launch {
                app.apiClient.setShuffle(nextShuffle, resolveTargetDeviceId())
            }
        }
    }

    private fun handleCycleRepeat() {
        val nextRepeat = _uiState.value.repeatMode.next()
        _uiState.value = _uiState.value.copy(repeatMode = nextRepeat)
        persistCurrentState()
        if (usingBuiltInDevice()) {
            nativeEngine.setRepeat(nextRepeat)
        } else {
            serviceScope.launch {
                app.apiClient.setRepeat(nextRepeat.apiValue, resolveTargetDeviceId())
            }
        }
    }

    private fun playSpecificTrack(
        contextUri: String?,
        contextName: String?,
        track: SpotifyTrack,
        trackIndex: Int,
        explicitTrackUris: List<String>?
    ) {
        isColdBootSession = false
        pendingPlayOnReady = false
        pendingTrackRequest = null
        consecutivePlaybackErrors = 0
        requestAudioFocus()

        _uiState.value = _uiState.value.copy(
            isLoading = true,
            currentTrack = track,
            currentContextUri = contextUri,
            currentContextName = contextName,
            positionMs = 0L,
            durationMs = track.durationMs,
            statusMessage = "Starting ${track.name}…"
        )
        updateMediaMetadataIfNeeded(track, track.durationMs)
        updateMediaSessionState(false, 0L)
        persistCurrentState(trackIndexOverride = trackIndex, wasPlayingOverride = true)
        refreshNotification()

        val targetDevice = resolveTargetDeviceId()
        if (targetDevice.isNullOrBlank()) {
            pendingTrackRequest = PendingTrackRequest(
                contextUri = contextUri,
                contextName = contextName,
                track = track,
                trackIndex = trackIndex,
                explicitTrackUris = explicitTrackUris
            )
            updateStatus("Connecting player… queued ${track.name}")
            ensureConnectedAndInitialized()
            return
        }

        val ui = _uiState.value
        val isLikedCollection = contextUri == SpotifyApiClient.LIKED_SONGS_URI
        val uris = if (isLikedCollection) {
            explicitTrackUris ?: app.playlistCache.findCachedTrackUrisByContextUri(contextUri)
        } else {
            explicitTrackUris
        }

        if (usingBuiltInDevice()) {
            val loaded = when {
                !uris.isNullOrEmpty() -> nativeEngine.loadTracks(
                    trackUris = uris.take(100),
                    offsetTrackUri = track.uri,
                    positionMs = 0L,
                    shuffle = ui.shuffleEnabled,
                    repeatMode = ui.repeatMode,
                    startPlaying = true
                )
                !contextUri.isNullOrBlank() -> nativeEngine.loadContext(
                    contextUri = contextUri,
                    offsetTrackUri = track.uri,
                    positionMs = 0L,
                    shuffle = ui.shuffleEnabled,
                    repeatMode = ui.repeatMode,
                    startPlaying = true
                )
                else -> nativeEngine.loadTracks(
                    trackUris = listOf(track.uri),
                    offsetTrackUri = track.uri,
                    positionMs = 0L,
                    shuffle = ui.shuffleEnabled,
                    repeatMode = ui.repeatMode,
                    startPlaying = true
                )
            }

            if (loaded) {
                hasActiveEnginePlayback = true
                app.diagnostics.add("Player", "Native load started for ${track.name}")
            } else {
                app.diagnostics.add("Player", "Native load command rejected; reconnecting")
                pendingTrackRequest = PendingTrackRequest(
                    contextUri = contextUri,
                    contextName = contextName,
                    track = track,
                    trackIndex = trackIndex,
                    explicitTrackUris = explicitTrackUris
                )
                ensureConnectedAndInitialized(forceReconnect = true)
            }
            return
        }

        serviceScope.launch {
            var result = app.apiClient.startPlayback(
                deviceId = targetDevice,
                contextUri = if (isLikedCollection) null else contextUri,
                trackUris = uris?.take(100),
                offsetTrackUri = track.uri,
                positionMs = 0L
            )
            if (result.isFailure && isDeviceNotFoundError(result.exceptionOrNull())) {
                app.diagnostics.add("Player", "Device 404 on external Connect; transferring playback and retrying")
                app.apiClient.transferPlayback(targetDevice, play = false)
                delay(650L)
                result = app.apiClient.startPlayback(
                    deviceId = targetDevice,
                    contextUri = if (isLikedCollection) null else contextUri,
                    trackUris = uris?.take(100),
                    offsetTrackUri = track.uri,
                    positionMs = 0L
                )
            }
            if (result.isSuccess) {
                _uiState.value = _uiState.value.copy(
                    isPlaying = true,
                    isLoading = false,
                    statusMessage = "Playing"
                )
                startPositionTicker()
                updateMediaSessionState(true, 0L)
                refreshNotification()
            } else {
                val err = result.exceptionOrNull()?.message ?: "Playback failed"
                app.diagnostics.add("Player", "startPlayback failed: $err")
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    isPlaying = false,
                    statusMessage = "Error: $err"
                )
                refreshNotification()
            }
        }
    }

    private fun resumeSavedPlayback() {
        val saved = app.playbackStateStore.load()
        val trackUri = saved.trackUri
        if (trackUri.isNullOrBlank() && saved.contextUri.isNullOrBlank()) {
            updateStatus("Pick a playlist to start playing")
            return
        }
        val targetDevice = resolveTargetDeviceId()
        if (targetDevice.isNullOrBlank()) {
            pendingPlayOnReady = true
            ensureConnectedAndInitialized()
            return
        }

        consecutivePlaybackErrors = 0
        requestAudioFocus()
        updateStatus("Resuming ${saved.trackName ?: "last playlist"}…")

        val isLikedCollection = saved.contextUri == SpotifyApiClient.LIKED_SONGS_URI
        val uris = if (isLikedCollection) {
            app.playlistCache.findCachedTrackUrisByContextUri(saved.contextUri).take(100)
        } else {
            null
        }

        if (usingBuiltInDevice()) {
            val loaded = when {
                !uris.isNullOrEmpty() -> nativeEngine.loadTracks(
                    trackUris = uris,
                    offsetTrackUri = trackUri,
                    positionMs = saved.positionMs,
                    shuffle = saved.shuffleEnabled,
                    repeatMode = saved.repeatMode,
                    startPlaying = true
                )
                !saved.contextUri.isNullOrBlank() -> nativeEngine.loadContext(
                    contextUri = saved.contextUri,
                    offsetTrackUri = trackUri,
                    positionMs = saved.positionMs,
                    shuffle = saved.shuffleEnabled,
                    repeatMode = saved.repeatMode,
                    startPlaying = true
                )
                !trackUri.isNullOrBlank() -> nativeEngine.loadTracks(
                    trackUris = listOf(trackUri),
                    offsetTrackUri = trackUri,
                    positionMs = saved.positionMs,
                    shuffle = saved.shuffleEnabled,
                    repeatMode = saved.repeatMode,
                    startPlaying = true
                )
                else -> false
            }

            if (loaded) {
                hasActiveEnginePlayback = true
                app.diagnostics.add("Player", "Native resumed saved track=${saved.trackName} @ ${saved.positionMs}ms")
            } else {
                pendingPlayOnReady = true
                app.diagnostics.add("Player", "Native resume failed to queue; reconnecting")
                ensureConnectedAndInitialized(forceReconnect = true)
            }
            return
        }

        serviceScope.launch {
            var res = app.apiClient.startPlayback(
                deviceId = targetDevice,
                contextUri = if (isLikedCollection) null else saved.contextUri,
                trackUris = uris,
                offsetTrackUri = trackUri,
                positionMs = saved.positionMs
            )

            if (res.isFailure && isDeviceNotFoundError(res.exceptionOrNull())) {
                app.diagnostics.add("Player", "Device 404 on external resume; transferring playback and retrying")
                app.apiClient.transferPlayback(targetDevice, play = false)
                delay(650L)
                res = app.apiClient.startPlayback(
                    deviceId = targetDevice,
                    contextUri = if (isLikedCollection) null else saved.contextUri,
                    trackUris = uris,
                    offsetTrackUri = trackUri,
                    positionMs = saved.positionMs
                )
            }

            if (res.isSuccess) {
                if (saved.shuffleEnabled) {
                    app.apiClient.setShuffle(true, targetDevice)
                }
                if (saved.repeatMode != RepeatMode.OFF) {
                    app.apiClient.setRepeat(saved.repeatMode.apiValue, targetDevice)
                }
                _uiState.value = _uiState.value.copy(
                    isPlaying = true,
                    isLoading = false,
                    statusMessage = "Playing"
                )
                startPositionTicker()
                updateMediaSessionState(true, saved.positionMs)
                refreshNotification()
                app.diagnostics.add("Player", "External Connect resumed saved track=${saved.trackName} @ ${saved.positionMs}ms")
            } else {
                val msg = res.exceptionOrNull()?.message ?: "Resume failed"
                app.diagnostics.add("Player", "Resume failed: $msg")
                updateStatus("Resume failed: $msg")
            }
        }
    }

    private fun restoreUiFromSaved(saved: SavedPlaybackState) {
        val restoredTrack = if (!saved.trackUri.isNullOrBlank()) {
            SpotifyTrack(
                id = saved.trackUri,
                uri = saved.trackUri,
                name = saved.trackName ?: "Last Played Track",
                artistName = saved.artistName ?: "",
                albumName = "",
                imageUrl = saved.albumArtUrl,
                durationMs = saved.durationMs
            )
        } else {
            null
        }

        _uiState.value = _uiState.value.copy(
            isLoggedIn = app.authManager.isLoggedIn(),
            requiresReauth = app.authManager.requiresReauth(),
            isPlaying = false,
            currentTrack = restoredTrack,
            currentContextUri = saved.contextUri,
            currentContextName = saved.contextName,
            positionMs = saved.positionMs,
            durationMs = saved.durationMs,
            shuffleEnabled = saved.shuffleEnabled,
            repeatMode = saved.repeatMode,
            activeDeviceId = saved.preferredDeviceId,
            activeDeviceName = if (saved.preferredDeviceId.isNullOrBlank()) "CarSpot Tbox" else "Spotify Connect",
            statusMessage = if (restoredTrack != null) "Ready to resume" else "Select a playlist"
        )
        updateMediaMetadataIfNeeded(restoredTrack, saved.durationMs)
        updateMediaSessionState(false, saved.positionMs)
    }

    private fun persistCurrentState(
        trackIndexOverride: Int? = null,
        wasPlayingOverride: Boolean? = null
    ) {
        val ui = _uiState.value
        val track = ui.currentTrack
        app.playbackStateStore.update { prev ->
            prev.copy(
                contextUri = ui.currentContextUri ?: prev.contextUri,
                contextName = ui.currentContextName ?: prev.contextName,
                trackUri = track?.uri ?: prev.trackUri,
                trackName = track?.name ?: prev.trackName,
                artistName = track?.artistName ?: prev.artistName,
                albumArtUrl = track?.imageUrl ?: prev.albumArtUrl,
                durationMs = if (ui.durationMs > 0L) ui.durationMs else prev.durationMs,
                positionMs = ui.positionMs,
                trackIndex = trackIndexOverride ?: prev.trackIndex,
                shuffleEnabled = ui.shuffleEnabled,
                repeatMode = ui.repeatMode,
                wasPlaying = wasPlayingOverride ?: ui.isPlaying
            )
        }
    }

    private fun startPositionTicker() {
        if (positionTickerJob?.isActive == true) return
        saveTickCounter = 0
        positionTickerJob = serviceScope.launch {
            while (isActive) {
                delay(1000L)
                val ui = _uiState.value
                if (!ui.isPlaying) break
                val nextPos = (ui.positionMs + 1000L).let { pos ->
                    if (ui.durationMs > 0L) pos.coerceAtMost(ui.durationMs) else pos
                }
                _uiState.value = ui.copy(positionMs = nextPos)
                updateMediaSessionState(true, nextPos)
                saveTickCounter++
                if (saveTickCounter >= 5) {
                    saveTickCounter = 0
                    persistCurrentState(wasPlayingOverride = true)
                }
            }
        }
    }

    private fun stopPositionTicker() {
        positionTickerJob?.cancel()
        positionTickerJob = null
    }

    private fun isDeviceNotFoundError(err: Throwable?): Boolean {
        return err is SpotifyApiClient.HttpStatusException && err.code == 404
    }

    private fun resolveTargetDeviceId(): String? {
        val preferred = app.playbackStateStore.load().preferredDeviceId
        return if (!preferred.isNullOrBlank()) preferred
        else NativePlayerEngine.resolveReadyDeviceId(nativeEngine.engineState.value)
    }

    private fun usingBuiltInDevice(): Boolean {
        return app.playbackStateStore.load().preferredDeviceId.isNullOrBlank()
    }

    private fun updateMediaMetadataIfNeeded(track: SpotifyTrack?, durationMs: Long) {
        val builder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, track?.name ?: "CarSpot")
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, track?.artistName ?: "Tap Play to Resume")
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, track?.albumName ?: "")
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durationMs)

        currentAlbumArtBitmap?.let {
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, it)
        }
        mediaSession.setMetadata(builder.build())

        val artUrl = track?.imageUrl
        if (!artUrl.isNullOrBlank() && artUrl != lastLoadedArtUrl) {
            lastLoadedArtUrl = artUrl
            serviceScope.launch {
                val bmp = app.imageLoader.loadBitmap(artUrl)
                if (bmp != null) {
                    currentAlbumArtBitmap = bmp
                    val updatedMeta = MediaMetadataCompat.Builder()
                        .putString(MediaMetadataCompat.METADATA_KEY_TITLE, track.name)
                        .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, track.artistName)
                        .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, track.albumName)
                        .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durationMs)
                        .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, bmp)
                        .build()
                    mediaSession.setMetadata(updatedMeta)
                    refreshNotification()
                }
            }
        }
    }

    private fun updateMediaSessionState(isPlaying: Boolean, positionMs: Long) {
        val stateCode = if (isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
        val speed = if (isPlaying) 1.0f else 0.0f
        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_SEEK_TO

        mediaSession.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(stateCode, positionMs.coerceAtLeast(0L), speed)
                .build()
        )
    }

    private fun primeMediaButtonPriority() {
        // Playing a tiny silent audio frame lets Android promote CarSpot's MediaSession
        // to the active media button target immediately after cold boot.
        serviceScope.launch(Dispatchers.IO) {
            try {
                val sampleRate = 22050
                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(2048)
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                val silence = ByteArray(minBuf)
                track.write(silence, 0, silence.size)
                track.play()
                delay(120L)
                track.stop()
                track.release()
                app.diagnostics.add("MediaKey", "Primed silent AudioTrack for cold-boot steering wheel priority")
            } catch (e: Exception) {
                app.diagnostics.add("MediaKey", "Silent AudioTrack prime skipped: ${e.message}")
            }
        }
    }

    private fun requestAudioFocus() {
        if (hasAudioFocus) return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(audioFocusListener)
            .build()
        audioFocusRequest = req
        val res = audioManager.requestAudioFocus(req)
        hasAudioFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
    }

    private fun abandonAudioFocus() {
        audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        hasAudioFocus = false
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CarSpot::PlaybackWakeLock")
        }
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(4 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) {
            runCatching { wakeLock?.release() }
        }
    }

    private fun registerShutdownReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SHUTDOWN)
            addAction("android.intent.action.QUICKBOOT_POWEROFF")
        }
        ContextCompat.registerReceiver(this, shutdownReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun registerNetworkObserver() {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                app.diagnostics.add("Network", "Internet network became available")
                serviceScope.launch {
                    ensureConnectedAndInitialized()
                }
            }

            override fun onLost(network: Network) {
                app.diagnostics.add("Network", "Internet connection lost")
                serviceScope.launch {
                    if (!isNetworkAvailable()) {
                        _uiState.value = _uiState.value.copy(
                            isConnected = false,
                            engineStatus = "Offline"
                        )
                    }
                }
            }
        }
        networkCallback = cb
        runCatching { connectivityManager.registerNetworkCallback(request, cb) }
    }

    private fun isNetworkAvailable(): Boolean {
        val active = connectivityManager.activeNetwork ?: return false
        val caps = connectivityManager.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun updateStatus(msg: String) {
        _uiState.value = _uiState.value.copy(statusMessage = msg)
        refreshNotification()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "CarSpot Media Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Persistent player for steering wheel controls"
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun startForegroundWithNotification() {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                0
            }
        )
    }

    private fun refreshNotification() {
        runCatching { notificationManager.notify(NOTIFICATION_ID, buildNotification()) }
    }

    private fun buildNotification(): Notification {
        val ui = _uiState.value
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val prevIntent = serviceActionPendingIntent(ACTION_PREVIOUS, 101)
        val playPauseIntent = serviceActionPendingIntent(ACTION_PLAY_PAUSE, 102)
        val nextIntent = serviceActionPendingIntent(ACTION_NEXT, 103)

        val playPauseIcon = if (ui.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        val playPauseLabel = if (ui.isPlaying) "Pause" else "Play"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_car_music)
            .setContentTitle(ui.currentTrack?.name ?: "CarSpot Ready")
            .setContentText(
                ui.currentTrack?.artistName?.ifBlank { ui.statusMessage } ?: ui.statusMessage
            )
            .setLargeIcon(currentAlbumArtBitmap)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(R.drawable.ic_prev, "Previous", prevIntent)
            .addAction(playPauseIcon, playPauseLabel, playPauseIntent)
            .addAction(R.drawable.ic_next, "Next", nextIntent)
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun serviceActionPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, CarSpotifyService::class.java).apply { this.action = action }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    companion object {
        private const val CHANNEL_ID = "carspot_playback"
        private const val NOTIFICATION_ID = 4201

        const val ACTION_BOOT_INIT = "com.carspot.player.action.BOOT_INIT"
        const val ACTION_PLAY_PAUSE = "com.carspot.player.action.PLAY_PAUSE"
        const val ACTION_PLAY_TRACK = "com.carspot.player.action.PLAY_TRACK"
        const val ACTION_NEXT = "com.carspot.player.action.NEXT"
        const val ACTION_PREVIOUS = "com.carspot.player.action.PREVIOUS"
        const val ACTION_SEEK = "com.carspot.player.action.SEEK"
        const val ACTION_TOGGLE_SHUFFLE = "com.carspot.player.action.TOGGLE_SHUFFLE"
        const val ACTION_CYCLE_REPEAT = "com.carspot.player.action.CYCLE_REPEAT"
        const val ACTION_RECONNECT = "com.carspot.player.action.RECONNECT"
        const val ACTION_ACTIVATE_ENGINE = "com.carspot.player.action.ACTIVATE_ENGINE"
        const val ACTION_LOGOUT = "com.carspot.player.action.LOGOUT"
        const val ACTION_STOP_SERVICE = "com.carspot.player.action.STOP_SERVICE"

        const val EXTRA_CONTEXT_URI = "extra_context_uri"
        const val EXTRA_CONTEXT_NAME = "extra_context_name"
        const val EXTRA_TRACK_URI = "extra_track_uri"
        const val EXTRA_TRACK_NAME = "extra_track_name"
        const val EXTRA_ARTIST_NAME = "extra_artist_name"
        const val EXTRA_ALBUM_ART_URL = "extra_album_art_url"
        const val EXTRA_DURATION_MS = "extra_duration_ms"
        const val EXTRA_TRACK_INDEX = "extra_track_index"
        const val EXTRA_TRACK_URIS = "extra_track_uris"
        const val EXTRA_POSITION_MS = "extra_position_ms"

        private val _uiState = MutableStateFlow(PlayerUiState())
        val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

        fun startAction(context: Context, action: String, configure: Intent.() -> Unit = {}) {
            val intent = Intent(context, CarSpotifyService::class.java).apply {
                this.action = action
                configure()
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
