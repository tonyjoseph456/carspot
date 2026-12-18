package com.carspot.player.auth

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

object PkceUtil {
    private const val CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
    private val secureRandom = SecureRandom()

    fun generateCodeVerifier(length: Int = 64): String {
        require(length in 43..128) { "PKCE code_verifier length must be between 43 and 128" }
        val sb = StringBuilder(length)
        for (i in 0 until length) {
            sb.append(CHARS[secureRandom.nextInt(CHARS.length)])
        }
        return sb.toString()
    }

    fun generateCodeChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(StandardCharsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }
}
