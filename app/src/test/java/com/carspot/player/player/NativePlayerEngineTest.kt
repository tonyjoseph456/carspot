package com.carspot.player.player

import com.carspot.player.model.RepeatMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePlayerEngineTest {

    @Test
    fun `resolveReadyDeviceId never returns stale deviceId when engine is not ready`() {
        val offlineWithStaleId = NativePlayerEngine.EngineState(
            isInitialized = true,
            isReady = false,
            deviceId = "stale_device_123"
        )
        assertNull(NativePlayerEngine.resolveReadyDeviceId(offlineWithStaleId))

        val readyBlankId = NativePlayerEngine.EngineState(
            isInitialized = true,
            isReady = true,
            deviceId = ""
        )
        assertNull(NativePlayerEngine.resolveReadyDeviceId(readyBlankId))

        val readyValidId = NativePlayerEngine.EngineState(
            isInitialized = true,
            isReady = true,
            deviceId = "native_device_456"
        )
        assertEquals("native_device_456", NativePlayerEngine.resolveReadyDeviceId(readyValidId))
    }

    @Test
    fun `shouldSkipReconnect blocks duplicate reconnects during active connect window`() {
        assertTrue(
            NativePlayerEngine.shouldSkipReconnect(
                isReady = true,
                isConnecting = false,
                connectStartedAtMs = 0L,
                nowMs = 10_000L
            )
        )
        assertTrue(
            NativePlayerEngine.shouldSkipReconnect(
                isReady = false,
                isConnecting = true,
                connectStartedAtMs = 5_000L,
                nowMs = 10_000L,
                timeoutMs = 20_000L
            )
        )
        assertFalse(
            NativePlayerEngine.shouldSkipReconnect(
                isReady = false,
                isConnecting = true,
                connectStartedAtMs = 5_000L,
                nowMs = 30_000L,
                timeoutMs = 20_000L
            )
        )
        assertFalse(
            NativePlayerEngine.shouldSkipReconnect(
                isReady = false,
                isConnecting = false,
                connectStartedAtMs = 5_000L,
                nowMs = 6_000L
            )
        )
    }

    @Test
    fun `toHexSha1 produces deterministic 40-char lowercase hex digest`() {
        val a = NativePlayerEngine.toHexSha1("CarSpot-Tbox-test")
        val b = NativePlayerEngine.toHexSha1("CarSpot-Tbox-test")
        assertEquals(40, a.length)
        assertEquals(a, b)
        assertTrue(a.matches(Regex("^[0-9a-f]{40}$")))
    }

    @Test
    fun `mergePlayerEventJson merges track, playback state, shuffle, repeat, and unavailable events`() {
        val initial = NativePlayerEngine.NativePlaybackSnapshot()

        val (withTrack, ev1) = NativePlayerEngine.mergePlayerEventJson(
            initial,
            """{"type":"track_changed","uri":"spotify:track:abc","track_id":"spotify:track:abc","name":"Night Drive","artist":"Artist A","album":"Drive","art_url":"https://i.scdn.co/image/1","duration_ms":210000}"""
        )
        assertNull(ev1)
        assertNotNull(withTrack.track)
        assertEquals("Night Drive", withTrack.track?.name)
        assertEquals("Artist A", withTrack.track?.artistName)
        assertEquals(210_000L, withTrack.durationMs)
        assertEquals(0L, withTrack.positionMs)

        val (playing, ev2) = NativePlayerEngine.mergePlayerEventJson(
            withTrack,
            """{"type":"playing","uri":"spotify:track:abc","position_ms":4200}"""
        )
        assertNull(ev2)
        assertTrue(playing.isPlaying)
        assertEquals(4200L, playing.positionMs)

        val (posUpdate, _) = NativePlayerEngine.mergePlayerEventJson(
            playing,
            """{"type":"position","uri":"spotify:track:abc","position_ms":9500}"""
        )
        assertTrue(posUpdate.isPlaying)
        assertEquals(9500L, posUpdate.positionMs)

        val (paused, _) = NativePlayerEngine.mergePlayerEventJson(
            posUpdate,
            """{"type":"paused","uri":"spotify:track:abc","position_ms":9800}"""
        )
        assertFalse(paused.isPlaying)
        assertEquals(9800L, paused.positionMs)

        val (shuffled, _) = NativePlayerEngine.mergePlayerEventJson(
            paused,
            """{"type":"shuffle","shuffle":true}"""
        )
        assertTrue(shuffled.shuffleEnabled)

        val (repeatTrack, _) = NativePlayerEngine.mergePlayerEventJson(
            shuffled,
            """{"type":"repeat","context":true,"track":true}"""
        )
        assertEquals(RepeatMode.TRACK, repeatTrack.repeatMode)

        val (repeatContext, _) = NativePlayerEngine.mergePlayerEventJson(
            repeatTrack,
            """{"type":"repeat","context":true,"track":false}"""
        )
        assertEquals(RepeatMode.CONTEXT, repeatContext.repeatMode)

        val (_, specialUnavailable) = NativePlayerEngine.mergePlayerEventJson(
            repeatContext,
            """{"type":"unavailable","uri":"spotify:track:abc"}"""
        )
        assertEquals("unavailable", specialUnavailable)
    }
}
