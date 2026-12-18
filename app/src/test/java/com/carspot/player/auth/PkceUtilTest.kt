package com.carspot.player.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PkceUtilTest {

    @Test
    fun generateCodeVerifier_validLengthAndCharset() {
        val verifier = PkceUtil.generateCodeVerifier(64)
        assertEquals(64, verifier.length)
        assertTrue(verifier.matches(Regex("^[A-Za-z0-9\\-._~]+$")))
    }

    @Test
    fun generateCodeChallenge_matchesRfc7636Vector() {
        // RFC 7636 Appendix B test vector:
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val expectedChallenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        assertEquals(expectedChallenge, PkceUtil.generateCodeChallenge(verifier))
    }
}
