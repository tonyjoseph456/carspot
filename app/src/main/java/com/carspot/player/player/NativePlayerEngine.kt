package com.carspot.player.player

import android.content.Context
import com.carspot.player.model.RepeatMode
import com.carspot.player.model.SpotifyTrack
import com.carspot.player.util.DiagnosticsLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID

class NativePlayerEngine(
    private val context: Context,
    private val diagnostics: DiagnosticsLog,
    private val onReadyCallback: (deviceId: String, userName: String) -> Unit,
    private val onDisconnectedCallback: (reason: String) -> Unit,
    private val onPlaybackUpdateCallback: (NativePlaybackSnapshot) -> Unit,
    private val onErrorCallback: (type: String, message: String) -> Unit
) {

    interface NativeCallback {
        fun onAudioStart()
        fun onAudioStop()
        fun onAudioWrite(length: Int)
        fun onReady(deviceId: String, userName: String)
        fun onDisconnected(reason: String)
        fun onPlayerEvent(json: String)
        fun onError(type: String, message: String)
        fun onNativeLog(tag: String, message: String)
    }

    data class EngineState(
        val isInitialized: Boolean = false,
        val isReady: Boolean = false,
        val deviceId: String? = null,
        val statusText: String = "Engine idle",
        val lastError: String? = null
    )

    data class NativePlaybackSnapshot(
        val isPlaying: Boolean = false,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
        val shuffleEnabled: Boolean = false,
        val repeatMode: RepeatMode = RepeatMode.OFF,
        val track: SpotifyTrack? = null
    )

    private val _engineState = MutableStateFlow(EngineState())
    val engineState: StateFlow<EngineState> = _engineState.asStateFlow()

    private val audioSink = NativeAudioTrackSink(diagnostics)
    private val snapshotLock = Any()
    private var currentSnapshot = NativePlaybackSnapshot()

    @Volatile
    private var isConnecting = false

    @Volatile
    private var connectStartedAtMs = 0L

    @Volatile
    private var lastAudioKeyErrorSeen = false

    val deviceId: String by lazy { getOrCreateDeviceId(context) }
    private val cacheRootDir: String by lazy { nativeCacheRoot(context).absolutePath }
    private val tmpRootDir: String by lazy { File(context.cacheDir, "librespot_tmp").apply { mkdirs() }.absolutePath }

    private val nativeCallback = object : NativeCallback {
        override fun onAudioStart() {
            audioSink.start()
        }

        override fun onAudioStop() {
            audioSink.stop()
        }

        override fun onAudioWrite(length: Int) {
            audioSink.writeFromDirectBuffer(length)
        }

        override fun onReady(deviceId: String, userName: String) {
            isConnecting = false
            lastAudioKeyErrorSeen = false
            diagnostics.add("NativeEngine", "librespot READY deviceId=$deviceId user=$userName")
            _engineState.value = EngineState(
                isInitialized = true,
                isReady = true,
                deviceId = deviceId,
                statusText = "Native engine ready",
                lastError = null
            )
            onReadyCallback(deviceId, userName)
        }

        override fun onDisconnected(reason: String) {
            isConnecting = false
            audioSink.stop()
            diagnostics.add("NativeEngine", "librespot DISCONNECTED ($reason)")
            _engineState.value = _engineState.value.copy(
                isReady = false,
                deviceId = null,
                statusText = "Native player disconnected ($reason)"
            )
            onDisconnectedCallback(reason)
        }

        override fun onPlayerEvent(json: String) {
            val (updated, specialEvent) = synchronized(snapshotLock) {
                val merged = mergePlayerEventJson(currentSnapshot, json)
                currentSnapshot = merged.first
                merged
            }
            if (specialEvent == "unavailable") {
                val hint = if (lastAudioKeyErrorSeen) {
                    "Spotify refused audio key for this track/account (error audio key 0 1)"
                } else {
                    "Track unavailable for native playback"
                }
                diagnostics.add("NativeEngine", "PlayerEvent Unavailable: $hint")
                onErrorCallback("unavailable", hint)
                return
            }
            if (specialEvent == "session_disconnected") {
                onDisconnectedCallback("player_session_disconnected")
                return
            }
            if (specialEvent == "session_connected") {
                return
            }
            onPlaybackUpdateCallback(updated)
        }

        override fun onError(type: String, message: String) {
            isConnecting = false
            audioSink.stop()
            diagnostics.add("NativeEngine", "Native Error [$type]: $message")
            _engineState.value = _engineState.value.copy(
                isReady = false,
                deviceId = null,
                statusText = "$type: $message",
                lastError = "$type: $message"
            )
            onErrorCallback(type, message)
        }

        override fun onNativeLog(tag: String, message: String) {
            if (message.contains("error audio key", ignoreCase = true)) {
                lastAudioKeyErrorSeen = true
            }
            diagnostics.add("Librespot", "$tag $message")
        }
    }

    fun initialize(
        forceReconnect: Boolean = false,
        accessToken: String? = null,
        clearCredentials: Boolean = false
    ) {
        if (!ensureLibraryLoaded(diagnostics)) {
            _engineState.value = _engineState.value.copy(
                isReady = false,
                deviceId = null,
                statusText = "Native library load failed",
                lastError = libraryLoadError
            )
            onErrorCallback("native_load_error", libraryLoadError ?: "Unable to load libcarspot_native.so")
            return
        }

        val state = _engineState.value
        if (!forceReconnect && !clearCredentials &&
            shouldSkipReconnect(state.isReady, isConnecting, connectStartedAtMs, System.currentTimeMillis())
        ) {
            return
        }

        isConnecting = true
        connectStartedAtMs = System.currentTimeMillis()
        lastAudioKeyErrorSeen = false
        audioSink.stop()

        _engineState.value = EngineState(
            isInitialized = true,
            isReady = false,
            deviceId = null,
            statusText = if (forceReconnect) "Reconnecting native Spotify engine…" else "Starting native Spotify engine…"
        )
        diagnostics.add(
            "NativeEngine",
            "Starting librespot (deviceId=${deviceId.take(8)}..., hasCreds=${hasCachedCredentials()}, hasToken=${!accessToken.isNullOrBlank()})"
        )

        val started = nativeStart(
            callback = nativeCallback,
            pcmBuffer = audioSink.pcmBuffer,
            deviceId = deviceId,
            deviceName = DEFAULT_DEVICE_NAME,
            cacheDir = cacheRootDir,
            tmpDir = tmpRootDir,
            accessToken = accessToken,
            clearCredentials = clearCredentials
        )
        if (!started) {
            isConnecting = false
            val err = "nativeStart rejected parameters"
            diagnostics.add("NativeEngine", err)
            _engineState.value = _engineState.value.copy(statusText = err, lastError = err)
            onErrorCallback("connect_error", err)
        }
    }

    fun loadContext(
        contextUri: String,
        offsetTrackUri: String?,
        positionMs: Long,
        shuffle: Boolean,
        repeatMode: RepeatMode,
        startPlaying: Boolean = true
    ): Boolean {
        if (!isLibraryLoaded) return false
        return nativeLoadContext(
            contextUri = contextUri,
            offsetTrackUri = offsetTrackUri,
            positionMs = positionMs.coerceAtLeast(0L),
            shuffle = shuffle,
            repeatContext = repeatMode == RepeatMode.CONTEXT,
            repeatTrack = repeatMode == RepeatMode.TRACK,
            startPlaying = startPlaying
        )
    }

    fun loadTracks(
        trackUris: List<String>,
        offsetTrackUri: String?,
        positionMs: Long,
        shuffle: Boolean,
        repeatMode: RepeatMode,
        startPlaying: Boolean = true
    ): Boolean {
        if (!isLibraryLoaded || trackUris.isEmpty()) return false
        return nativeLoadTracks(
            trackUris = trackUris.toTypedArray(),
            offsetTrackUri = offsetTrackUri,
            positionMs = positionMs.coerceAtLeast(0L),
            shuffle = shuffle,
            repeatContext = repeatMode == RepeatMode.CONTEXT,
            repeatTrack = repeatMode == RepeatMode.TRACK,
            startPlaying = startPlaying
        )
    }

    fun play(): Boolean = isLibraryLoaded && nativePlay()

    fun pause(): Boolean = isLibraryLoaded && nativePause()

    fun nextTrack(): Boolean = isLibraryLoaded && nativeNext()

    fun previousTrack(): Boolean = isLibraryLoaded && nativePrevious()

    fun seek(positionMs: Long): Boolean = isLibraryLoaded && nativeSeek(positionMs.coerceAtLeast(0L))

    fun setShuffle(enabled: Boolean): Boolean = isLibraryLoaded && nativeSetShuffle(enabled)

    fun setRepeat(mode: RepeatMode): Boolean =
        isLibraryLoaded && nativeSetRepeat(mode == RepeatMode.CONTEXT, mode == RepeatMode.TRACK)

    fun setVolume(volume: Float) {
        audioSink.setVolume(volume)
    }

    fun hasCachedCredentials(): Boolean {
        if (isLibraryLoaded) {
            return nativeHasCachedCredentials(cacheRootDir)
        }
        return hasCachedCredentialsOnDisk(context)
    }

    fun clearCachedCredentials() {
        audioSink.stop()
        if (isLibraryLoaded) {
            nativeClearCachedCredentials(cacheRootDir)
        } else {
            runCatching { File(File(cacheRootDir, "creds"), "credentials.json").delete() }
        }
    }

    fun destroy(clearCredentials: Boolean = false) {
        isConnecting = false
        connectStartedAtMs = 0L
        if (isLibraryLoaded) {
            nativeStop()
            if (clearCredentials) {
                nativeClearCachedCredentials(cacheRootDir)
            }
        } else if (clearCredentials) {
            runCatching { File(File(cacheRootDir, "creds"), "credentials.json").delete() }
        }
        audioSink.release()
        _engineState.value = EngineState()
    }

    companion object {
        const val DEFAULT_DEVICE_NAME = "CarSpot Tbox"
        private const val PREFS_NAME = "carspot_native_engine"
        private const val KEY_DEVICE_ID = "native_device_id"
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 20_000L

        @Volatile
        private var isLibraryLoaded = false

        @Volatile
        private var libraryLoadError: String? = null

        @Synchronized
        fun ensureLibraryLoaded(diagnostics: DiagnosticsLog? = null): Boolean {
            if (isLibraryLoaded) return true
            return try {
                System.loadLibrary("carspot_native")
                isLibraryLoaded = true
                libraryLoadError = null
                true
            } catch (t: Throwable) {
                libraryLoadError = t.message ?: t.javaClass.simpleName
                diagnostics?.add("NativeEngine", "Failed loading libcarspot_native.so: $libraryLoadError")
                false
            }
        }

        fun nativeCacheRoot(context: Context): File {
            return File(context.filesDir, "librespot_cache").apply { mkdirs() }
        }

        fun hasCachedCredentialsOnDisk(context: Context): Boolean {
            val file = File(File(nativeCacheRoot(context), "creds"), "credentials.json")
            return file.exists() && file.length() > 0L
        }

        fun getOrCreateDeviceId(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val existing = prefs.getString(KEY_DEVICE_ID, null)
            if (!existing.isNullOrBlank() && existing.length == 40) {
                return existing
            }
            val generated = toHexSha1("CarSpot-Tbox-${UUID.randomUUID()}")
            prefs.edit().putString(KEY_DEVICE_ID, generated).commit()
            return generated
        }

        fun toHexSha1(input: String): String {
            val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(StandardCharsets.UTF_8))
            val hex = StringBuilder(digest.size * 2)
            for (b in digest) {
                val i = b.toInt() and 0xFF
                if (i < 16) hex.append('0')
                hex.append(Integer.toHexString(i))
            }
            return hex.toString()
        }

        fun resolveReadyDeviceId(state: EngineState): String? {
            return if (state.isReady && !state.deviceId.isNullOrBlank()) state.deviceId else null
        }

        fun shouldSkipReconnect(
            isReady: Boolean,
            isConnecting: Boolean,
            connectStartedAtMs: Long,
            nowMs: Long,
            timeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS
        ): Boolean {
            if (isReady) return true
            return isConnecting && (nowMs - connectStartedAtMs) in 0L until timeoutMs
        }

        fun mergePlayerEventJson(
            prev: NativePlaybackSnapshot,
            json: String
        ): Pair<NativePlaybackSnapshot, String?> {
            val obj = try {
                JSONObject(json)
            } catch (_: Exception) {
                return prev to null
            }
            return when (val type = obj.optString("type", "")) {
                "track_changed" -> {
                    val uri = obj.optString("uri", "")
                    val name = obj.optString("name", "")
                    val durationMs = obj.optLong("duration_ms", prev.durationMs)
                    val track = if (uri.isNotBlank() && name.isNotBlank()) {
                        SpotifyTrack(
                            id = obj.optString("track_id", uri),
                            uri = uri,
                            name = name,
                            artistName = obj.optString("artist", ""),
                            albumName = obj.optString("album", ""),
                            imageUrl = obj.optString("art_url", "").ifBlank { null },
                            durationMs = durationMs
                        )
                    } else {
                        prev.track
                    }
                    val trackChanged = uri.isNotBlank() && uri != prev.track?.uri
                    prev.copy(
                        track = track,
                        durationMs = if (durationMs > 0L) durationMs else prev.durationMs,
                        positionMs = if (trackChanged) 0L else prev.positionMs
                    ) to null
                }
                "playing" -> prev.copy(
                    isPlaying = true,
                    positionMs = obj.optLong("position_ms", prev.positionMs).coerceAtLeast(0L)
                ) to null
                "paused" -> prev.copy(
                    isPlaying = false,
                    positionMs = obj.optLong("position_ms", prev.positionMs).coerceAtLeast(0L)
                ) to null
                "stopped" -> prev.copy(isPlaying = false) to null
                "loading" -> prev.copy(
                    positionMs = obj.optLong("position_ms", prev.positionMs).coerceAtLeast(0L)
                ) to null
                "position" -> prev.copy(
                    positionMs = obj.optLong("position_ms", prev.positionMs).coerceAtLeast(0L)
                ) to null
                "shuffle" -> prev.copy(
                    shuffleEnabled = obj.optBoolean("shuffle", prev.shuffleEnabled)
                ) to null
                "repeat" -> {
                    val repeatContext = obj.optBoolean("context", false)
                    val repeatTrack = obj.optBoolean("track", false)
                    val mode = when {
                        repeatTrack -> RepeatMode.TRACK
                        repeatContext -> RepeatMode.CONTEXT
                        else -> RepeatMode.OFF
                    }
                    prev.copy(repeatMode = mode) to null
                }
                "unavailable", "session_connected", "session_disconnected" -> prev to type
                else -> prev to null
            }
        }

        @JvmStatic
        private external fun nativeStart(
            callback: NativeCallback,
            pcmBuffer: ByteBuffer,
            deviceId: String,
            deviceName: String,
            cacheDir: String,
            tmpDir: String,
            accessToken: String?,
            clearCredentials: Boolean
        ): Boolean

        @JvmStatic
        private external fun nativeLoadContext(
            contextUri: String,
            offsetTrackUri: String?,
            positionMs: Long,
            shuffle: Boolean,
            repeatContext: Boolean,
            repeatTrack: Boolean,
            startPlaying: Boolean
        ): Boolean

        @JvmStatic
        private external fun nativeLoadTracks(
            trackUris: Array<String>,
            offsetTrackUri: String?,
            positionMs: Long,
            shuffle: Boolean,
            repeatContext: Boolean,
            repeatTrack: Boolean,
            startPlaying: Boolean
        ): Boolean

        @JvmStatic
        private external fun nativePlay(): Boolean

        @JvmStatic
        private external fun nativePause(): Boolean

        @JvmStatic
        private external fun nativeNext(): Boolean

        @JvmStatic
        private external fun nativePrevious(): Boolean

        @JvmStatic
        private external fun nativeSeek(positionMs: Long): Boolean

        @JvmStatic
        private external fun nativeSetShuffle(enabled: Boolean): Boolean

        @JvmStatic
        private external fun nativeSetRepeat(repeatContext: Boolean, repeatTrack: Boolean): Boolean

        @JvmStatic
        private external fun nativeStop()

        @JvmStatic
        private external fun nativeHasCachedCredentials(cacheDir: String): Boolean

        @JvmStatic
        private external fun nativeClearCachedCredentials(cacheDir: String)
    }
}
