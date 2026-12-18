package com.carspot.player.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceAuthParserTest {

    @Test
    fun `parseDeviceAuthResponse extracts all RFC 8628 fields`() {
        val json = """
            {
              "device_code": "DEV_CODE_123",
              "user_code": "WXYZ12",
              "verification_uri": "https://spotify.com/pair",
              "verification_uri_complete": "https://spotify.com/pair?code=WXYZ12",
              "expires_in": 3599,
              "interval": 5
            }
        """.trimIndent()

        val parsed = SpotifyAuthManager.parseDeviceAuthResponse(json)
        assertEquals("DEV_CODE_123", parsed.deviceCode)
        assertEquals("WXYZ12", parsed.userCode)
        assertEquals("https://spotify.com/pair", parsed.verificationUri)
        assertEquals("https://spotify.com/pair?code=WXYZ12", parsed.verificationUriComplete)
        assertEquals(3599, parsed.expiresInSec)
        assertEquals(5, parsed.intervalSec)
    }

    @Test
    fun `parseDevicePollError maps pending, slow_down, and terminal failures`() {
        assertEquals(
            SpotifyAuthManager.DeviceAuthPollResult.Pending,
            SpotifyAuthManager.parseDevicePollError("""{"error":"authorization_pending"}""", 5)
        )

        val slow = SpotifyAuthManager.parseDevicePollError("""{"error":"slow_down"}""", 5)
        assertTrue(slow is SpotifyAuthManager.DeviceAuthPollResult.SlowDown)
        assertEquals(10, (slow as SpotifyAuthManager.DeviceAuthPollResult.SlowDown).nextIntervalSec)

        val expired = SpotifyAuthManager.parseDevicePollError("""{"error":"expired_token"}""", 5)
        assertTrue(expired is SpotifyAuthManager.DeviceAuthPollResult.Failed)
    }
}
