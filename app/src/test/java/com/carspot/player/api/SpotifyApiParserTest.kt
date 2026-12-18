package com.carspot.player.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyApiParserTest {

    @Test
    fun parsePlaylistsPage_extractsPlaylistsAndNextCursor() {
        val json = """
            {
              "items": [
                {
                  "id": "pl_1",
                  "uri": "spotify:playlist:pl_1",
                  "name": "Drive Mix",
                  "owner": { "display_name": "Tony" },
                  "tracks": { "total": 42 },
                  "images": [
                    { "url": "https://img/large.jpg" },
                    { "url": "https://img/med.jpg" }
                  ]
                }
              ],
              "next": "https://api.spotify.com/v1/me/playlists?offset=50"
            }
        """.trimIndent()

        val (playlists, next) = SpotifyApiParser.parsePlaylistsPage(json)
        assertEquals(1, playlists.size)
        assertEquals("pl_1", playlists[0].id)
        assertEquals("Drive Mix", playlists[0].name)
        assertEquals(42, playlists[0].trackCount)
        assertEquals("https://img/med.jpg", playlists[0].imageUrl)
        assertEquals("https://api.spotify.com/v1/me/playlists?offset=50", next)
    }

    @Test
    fun parsePlaylistItemsPage_supportsBoth2026ItemWrapperAndLegacyTrackWrapper() {
        val json = """
            {
              "items": [
                {
                  "is_local": false,
                  "item": {
                    "id": "t1",
                    "uri": "spotify:track:t1",
                    "type": "track",
                    "name": "Midnight City",
                    "duration_ms": 243000,
                    "artists": [{ "name": "M83" }],
                    "album": {
                      "name": "Hurry Up, We're Dreaming",
                      "images": [{ "url": "https://img/m83.jpg" }]
                    }
                  }
                },
                {
                  "is_local": false,
                  "track": {
                    "id": "t2",
                    "uri": "spotify:track:t2",
                    "type": "track",
                    "name": "Blinding Lights",
                    "duration_ms": 200000,
                    "artists": [{ "name": "The Weeknd" }],
                    "album": { "name": "After Hours", "images": [] }
                  }
                },
                {
                  "is_local": true,
                  "track": {
                    "id": "local_1",
                    "uri": "spotify:local:xyz",
                    "type": "track",
                    "name": "Local File"
                  }
                }
              ],
              "next": null
            }
        """.trimIndent()

        val (tracks, next) = SpotifyApiParser.parsePlaylistItemsPage(json)
        assertNull(next)
        assertEquals(2, tracks.size)
        assertEquals("Midnight City", tracks[0].name)
        assertEquals("M83", tracks[0].artistName)
        assertEquals("https://img/m83.jpg", tracks[0].imageUrl)
        assertEquals("Blinding Lights", tracks[1].name)
        assertEquals("The Weeknd", tracks[1].artistName)
    }

    @Test
    fun parseSavedTracksPage_extractsLikedSongs() {
        val json = """
            {
              "items": [
                {
                  "track": {
                    "id": "liked1",
                    "uri": "spotify:track:liked1",
                    "type": "track",
                    "name": "Nightcall",
                    "duration_ms": 258000,
                    "artists": [{ "name": "Kavinsky" }],
                    "album": { "name": "OutRun", "images": [{ "url": "https://img/kav.jpg" }] }
                  }
                }
              ],
              "next": null
            }
        """.trimIndent()

        val (tracks, next) = SpotifyApiParser.parseSavedTracksPage(json)
        assertNull(next)
        assertEquals(1, tracks.size)
        assertEquals("Nightcall", tracks[0].name)
        assertEquals("Kavinsky", tracks[0].artistName)
    }

    @Test
    fun parseDevices_extractsActiveAndInactiveDevices() {
        val json = """
            {
              "devices": [
                {
                  "id": "dev_tbox",
                  "name": "CarSpot Tbox",
                  "type": "Computer",
                  "is_active": true,
                  "volume_percent": 100
                },
                {
                  "id": "dev_phone",
                  "name": "Pixel Phone",
                  "type": "Smartphone",
                  "is_active": false,
                  "volume_percent": 80
                }
              ]
            }
        """.trimIndent()

        val devices = SpotifyApiParser.parseDevices(json)
        assertEquals(2, devices.size)
        assertTrue(devices[0].isActive)
        assertEquals("dev_tbox", devices[0].id)
        assertEquals("Pixel Phone", devices[1].name)
    }
}
