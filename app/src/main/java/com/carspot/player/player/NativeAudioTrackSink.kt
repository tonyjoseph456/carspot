package com.carspot.player.player

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.carspot.player.util.DiagnosticsLog
import java.nio.ByteBuffer

class NativeAudioTrackSink(
    private val diagnostics: DiagnosticsLog
) {
    val pcmBuffer: ByteBuffer = ByteBuffer.allocateDirect(PCM_BUFFER_CAPACITY)

    private val trackLock = Any()

    @Volatile
    private var audioTrack: AudioTrack? = null

    @Volatile
    private var isStopped = false

    @Volatile
    private var currentVolume = 1.0f

    fun start() {
        synchronized(trackLock) {
            isStopped = false
            val track = ensureAudioTrackLocked() ?: return
            runCatching {
                track.setVolume(currentVolume)
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    track.play()
                }
            }.onFailure { e ->
                diagnostics.add("AudioSink", "AudioTrack start error: ${e.message}")
            }
        }
    }

    fun writeFromDirectBuffer(length: Int) {
        if (isStopped || length <= 0) return
        val boundedLength = length.coerceAtMost(PCM_BUFFER_CAPACITY)
        val track = synchronized(trackLock) {
            if (isStopped) null else ensureAudioTrackLocked()
        } ?: return

        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
            runCatching {
                track.setVolume(currentVolume)
                track.play()
            }
        }

        pcmBuffer.position(0)
        pcmBuffer.limit(boundedLength)
        val written = track.write(pcmBuffer, boundedLength, AudioTrack.WRITE_BLOCKING)
        if (written < 0 && !isStopped) {
            diagnostics.add("AudioSink", "AudioTrack.write returned error $written")
        }
    }

    fun stop() {
        isStopped = true
        synchronized(trackLock) {
            val track = audioTrack ?: return
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                }
                track.flush()
            }.onFailure { e ->
                diagnostics.add("AudioSink", "AudioTrack stop/flush error: ${e.message}")
            }
        }
    }

    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        currentVolume = clamped
        synchronized(trackLock) {
            runCatching { audioTrack?.setVolume(clamped) }
        }
    }

    fun release() {
        isStopped = true
        synchronized(trackLock) {
            val track = audioTrack ?: return
            audioTrack = null
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                }
                track.flush()
                track.stop()
            }
            runCatching { track.release() }
        }
    }

    private fun ensureAudioTrackLocked(): AudioTrack? {
        val existing = audioTrack
        if (existing != null && existing.state == AudioTrack.STATE_INITIALIZED) {
            return existing
        }
        runCatching { existing?.release() }
        audioTrack = null

        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            diagnostics.add("AudioSink", "Invalid AudioTrack.getMinBufferSize: $minBuf")
            return null
        }

        val bufferSize = maxOf(minBuf * 4, MIN_STREAM_BUFFER_BYTES)
        val created = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE_HZ)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            diagnostics.add("AudioSink", "AudioTrack creation failed: ${e.message}")
            return null
        }

        if (created.state != AudioTrack.STATE_INITIALIZED) {
            diagnostics.add("AudioSink", "AudioTrack failed initialization (state=${created.state})")
            runCatching { created.release() }
            return null
        }

        created.setVolume(currentVolume)
        audioTrack = created
        return created
    }

    companion object {
        const val PCM_BUFFER_CAPACITY = 65536
        private const val SAMPLE_RATE_HZ = 44100
        private const val MIN_STREAM_BUFFER_BYTES = 32768
    }
}
