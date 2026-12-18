package com.carspot.player.auth

import android.content.Context
import android.net.Uri
import com.carspot.player.data.AtomicFileStorage
import com.carspot.player.util.DiagnosticsLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException

class SpotifyAuthManager(
    context: Context,
    private val httpClient: OkHttpClient,
    private val diagnostics: DiagnosticsLog
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val backupFile = File(context.filesDir, "auth_backup.json")
    private val refreshMutex = Mutex()
    private val stateLock = Any()

    data class DeviceAuthStart(
        val deviceCode: String,
        val userCode: String,
        val verificationUri: String,
        val verificationUriComplete: String,
        val expiresInSec: Int,
        val intervalSec: Int
    )

    sealed class DeviceAuthPollResult {
        data object Pending : DeviceAuthPollResult()
        data class SlowDown(val nextIntervalSec: Int) : DeviceAuthPollResult()
        data object Success : DeviceAuthPollResult()
        data class Failed(val error: String) : DeviceAuthPollResult()
    }

    data class AuthSnapshot(
        val clientId: String = "",
        val accessToken: String? = null,
        val refreshToken: String? = null,
        val expiresAtMs: Long = 0L,
        val userName: String? = null,
        val userProduct: String? = null,
        val pendingCodeVerifier: String? = null,
        val requiresReauth: Boolean = false
    )

    @Volatile
    private var cached: AuthSnapshot = loadInitialSnapshot()

    private fun loadInitialSnapshot(): AuthSnapshot {
        synchronized(stateLock) {
            val fromPrefs = readFromPrefs()
            val fromFile = readFromBackupFile()
            val chosen = when {
                !fromPrefs.refreshToken.isNullOrBlank() -> fromPrefs
                !fromFile?.refreshToken.isNullOrBlank() -> {
                    diagnostics.add("Auth", "Recovered auth tokens from atomic backup file")
                    fromFile!!
                }
                fromPrefs.clientId.isNotBlank() -> fromPrefs
                fromFile != null -> fromFile
                else -> AuthSnapshot()
            }
            persistLocked(chosen)
            return chosen
        }
    }

    private fun readFromPrefs(): AuthSnapshot {
        return AuthSnapshot(
            clientId = prefs.getString(KEY_CLIENT_ID, "") ?: "",
            accessToken = prefs.getString(KEY_ACCESS_TOKEN, null),
            refreshToken = prefs.getString(KEY_REFRESH_TOKEN, null),
            expiresAtMs = prefs.getLong(KEY_EXPIRES_AT_MS, 0L),
            userName = prefs.getString(KEY_USER_NAME, null),
            userProduct = prefs.getString(KEY_USER_PRODUCT, null),
            pendingCodeVerifier = prefs.getString(KEY_PENDING_VERIFIER, null),
            requiresReauth = prefs.getBoolean(KEY_REQUIRES_REAUTH, false)
        )
    }

    private fun readFromBackupFile(): AuthSnapshot? {
        val raw = AtomicFileStorage.readStringSafe(backupFile) ?: return null
        return try {
            val obj = JSONObject(raw)
            AuthSnapshot(
                clientId = obj.optString("clientId", ""),
                accessToken = obj.optStringOrNull("accessToken"),
                refreshToken = obj.optStringOrNull("refreshToken"),
                expiresAtMs = obj.optLong("expiresAtMs", 0L),
                userName = obj.optStringOrNull("userName"),
                userProduct = obj.optStringOrNull("userProduct"),
                pendingCodeVerifier = obj.optStringOrNull("pendingCodeVerifier"),
                requiresReauth = obj.optBoolean("requiresReauth", false)
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun persistLocked(snapshot: AuthSnapshot) {
        cached = snapshot
        prefs.edit()
            .putString(KEY_CLIENT_ID, snapshot.clientId)
            .putString(KEY_ACCESS_TOKEN, snapshot.accessToken)
            .putString(KEY_REFRESH_TOKEN, snapshot.refreshToken)
            .putLong(KEY_EXPIRES_AT_MS, snapshot.expiresAtMs)
            .putString(KEY_USER_NAME, snapshot.userName)
            .putString(KEY_USER_PRODUCT, snapshot.userProduct)
            .putString(KEY_PENDING_VERIFIER, snapshot.pendingCodeVerifier)
            .putBoolean(KEY_REQUIRES_REAUTH, snapshot.requiresReauth)
            .commit()

        val json = JSONObject().apply {
            put("clientId", snapshot.clientId)
            put("accessToken", snapshot.accessToken ?: JSONObject.NULL)
            put("refreshToken", snapshot.refreshToken ?: JSONObject.NULL)
            put("expiresAtMs", snapshot.expiresAtMs)
            put("userName", snapshot.userName ?: JSONObject.NULL)
            put("userProduct", snapshot.userProduct ?: JSONObject.NULL)
            put("pendingCodeVerifier", snapshot.pendingCodeVerifier ?: JSONObject.NULL)
            put("requiresReauth", snapshot.requiresReauth)
        }.toString()
        AtomicFileStorage.writeStringAtomic(backupFile, json)
    }

    fun getClientId(): String = synchronized(stateLock) { cached.clientId }

    fun setClientId(clientId: String) {
        synchronized(stateLock) {
            persistLocked(cached.copy(clientId = clientId.trim()))
        }
    }

    fun isLoggedIn(): Boolean = synchronized(stateLock) {
        !cached.refreshToken.isNullOrBlank() && cached.clientId.isNotBlank()
    }

    fun isNativeCompatibleAuth(): Boolean = synchronized(stateLock) {
        isLoggedIn() && cached.clientId == KEYMASTER_CLIENT_ID
    }

    fun requiresReauth(): Boolean = synchronized(stateLock) { cached.requiresReauth }

    fun getUserName(): String? = synchronized(stateLock) { cached.userName }

    fun getUserProduct(): String? = synchronized(stateLock) { cached.userProduct }

    fun updateUserProfile(name: String?, product: String?) {
        synchronized(stateLock) {
            persistLocked(cached.copy(userName = name, userProduct = product))
        }
    }

    fun buildAuthorizationUri(clientIdInput: String): Uri {
        val cleanClientId = clientIdInput.trim()
        val verifier = PkceUtil.generateCodeVerifier()
        val challenge = PkceUtil.generateCodeChallenge(verifier)
        synchronized(stateLock) {
            persistLocked(cached.copy(clientId = cleanClientId, pendingCodeVerifier = verifier))
        }
        diagnostics.add("Auth", "Built PKCE auth URL for clientId=${cleanClientId.take(6)}...")
        return Uri.parse(AUTH_URL).buildUpon()
            .appendQueryParameter("client_id", cleanClientId)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("scope", SCOPES)
            .appendQueryParameter("show_dialog", "false")
            .build()
    }

    suspend fun exchangeCodeForToken(code: String): Result<Unit> = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            val snap = synchronized(stateLock) { cached }
            val verifier = snap.pendingCodeVerifier
            if (snap.clientId.isBlank() || verifier.isNullOrBlank()) {
                return@withLock Result.failure(IllegalStateException("Missing client_id or PKCE verifier"))
            }

            val body = FormBody.Builder()
                .add("client_id", snap.clientId)
                .add("grant_type", "authorization_code")
                .add("code", code)
                .add("redirect_uri", REDIRECT_URI)
                .add("code_verifier", verifier)
                .build()

            val request = Request.Builder()
                .url(TOKEN_URL)
                .post(body)
                .build()

            try {
                httpClient.newCall(request).execute().use { resp ->
                    val respText = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        diagnostics.add("Auth", "Token exchange HTTP ${resp.code}: $respText")
                        return@withLock Result.failure(IOException("Spotify auth failed (${resp.code}): $respText"))
                    }
                    val obj = JSONObject(respText)
                    val access = obj.getString("access_token")
                    val refresh = obj.optString("refresh_token", snap.refreshToken ?: "")
                    val expiresInSec = obj.optLong("expires_in", 3600L)
                    val expiresAt = System.currentTimeMillis() + (expiresInSec * 1000L)

                    synchronized(stateLock) {
                        persistLocked(
                            cached.copy(
                                accessToken = access,
                                refreshToken = refresh.ifBlank { cached.refreshToken },
                                expiresAtMs = expiresAt,
                                pendingCodeVerifier = null,
                                requiresReauth = false
                            )
                        )
                    }
                    diagnostics.add("Auth", "OAuth PKCE login succeeded (expires in ${expiresInSec}s)")
                    Result.success(Unit)
                }
            } catch (e: Exception) {
                diagnostics.add("Auth", "Token exchange exception: ${e.message}")
                Result.failure(e)
            }
        }
    }

    suspend fun getValidAccessToken(forceRefresh: Boolean = false): String? = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            val snap = synchronized(stateLock) { cached }
            val now = System.currentTimeMillis()
            if (!forceRefresh &&
                !snap.accessToken.isNullOrBlank() &&
                snap.expiresAtMs - now > EXPIRY_SAFETY_MARGIN_MS
            ) {
                return@withLock snap.accessToken
            }

            val refreshToken = snap.refreshToken
            if (refreshToken.isNullOrBlank() || snap.clientId.isBlank()) {
                return@withLock null
            }

            val body = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("refresh_token", refreshToken)
                .add("client_id", snap.clientId)
                .build()

            val request = Request.Builder()
                .url(TOKEN_URL)
                .post(body)
                .build()

            try {
                httpClient.newCall(request).execute().use { resp ->
                    val respText = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        val obj = JSONObject(respText)
                        val newAccess = obj.getString("access_token")
                        val maybeNewRefresh = obj.optString("refresh_token", "")
                        val expiresInSec = obj.optLong("expires_in", 3600L)
                        val expiresAt = System.currentTimeMillis() + (expiresInSec * 1000L)

                        synchronized(stateLock) {
                            persistLocked(
                                cached.copy(
                                    accessToken = newAccess,
                                    refreshToken = if (maybeNewRefresh.isNotBlank()) maybeNewRefresh else cached.refreshToken,
                                    expiresAtMs = expiresAt,
                                    requiresReauth = false
                                )
                            )
                        }
                        diagnostics.add("Auth", "Access token refreshed successfully")
                        return@withLock newAccess
                    }

                    // CRITICAL: Never clear refresh_token on transient HTTP errors (5xx/429/etc.).
                    // Only flag requiresReauth on explicit invalid_grant.
                    if (resp.code == 400 && respText.contains("invalid_grant", ignoreCase = true)) {
                        diagnostics.add("Auth", "Refresh token revoked (invalid_grant) - user re-login needed")
                        synchronized(stateLock) {
                            persistLocked(cached.copy(accessToken = null, requiresReauth = true))
                        }
                        return@withLock null
                    }

                    diagnostics.add("Auth", "Token refresh transient HTTP ${resp.code}; keeping refresh token")
                    return@withLock if (!forceRefresh && !snap.accessToken.isNullOrBlank() && snap.expiresAtMs > now) {
                        snap.accessToken
                    } else {
                        null
                    }
                }
            } catch (e: IOException) {
                diagnostics.add("Auth", "Network offline during token refresh (${e.message}); keeping tokens")
                return@withLock if (!forceRefresh && !snap.accessToken.isNullOrBlank() && snap.expiresAtMs > now) {
                    snap.accessToken
                } else {
                    null
                }
            } catch (e: Exception) {
                diagnostics.add("Auth", "Unexpected refresh error: ${e.message}")
                return@withLock null
            }
        }
    }

    suspend fun startDeviceAuthorization(): Result<DeviceAuthStart> = withContext(Dispatchers.IO) {
        val body = FormBody.Builder()
            .add("client_id", KEYMASTER_CLIENT_ID)
            .add("scope", SCOPES)
            .build()

        val request = Request.Builder()
            .url(DEVICE_AUTH_URL)
            .post(body)
            .build()

        try {
            httpClient.newCall(request).execute().use { resp ->
                val respText = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    diagnostics.add("Auth", "Device auth start HTTP ${resp.code}: $respText")
                    return@withContext Result.failure(
                        IOException("Device pairing start failed (${resp.code}): $respText")
                    )
                }
                val start = parseDeviceAuthResponse(respText)
                diagnostics.add("Auth", "Device pairing started; code=${start.userCode}")
                Result.success(start)
            }
        } catch (e: Exception) {
            diagnostics.add("Auth", "Device auth start exception: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun pollDeviceAuthorization(
        deviceCode: String,
        currentIntervalSec: Int
    ): DeviceAuthPollResult = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            val body = FormBody.Builder()
                .add("client_id", KEYMASTER_CLIENT_ID)
                .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                .add("device_code", deviceCode)
                .build()

            val request = Request.Builder()
                .url(TOKEN_URL)
                .post(body)
                .build()

            try {
                httpClient.newCall(request).execute().use { resp ->
                    val respText = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        val obj = JSONObject(respText)
                        val access = obj.getString("access_token")
                        val refresh = obj.optString("refresh_token", "")
                        val expiresInSec = obj.optLong("expires_in", 3600L)
                        val expiresAt = System.currentTimeMillis() + (expiresInSec * 1000L)

                        synchronized(stateLock) {
                            persistLocked(
                                cached.copy(
                                    clientId = KEYMASTER_CLIENT_ID,
                                    accessToken = access,
                                    refreshToken = refresh.ifBlank { cached.refreshToken },
                                    expiresAtMs = expiresAt,
                                    pendingCodeVerifier = null,
                                    requiresReauth = false
                                )
                            )
                        }
                        diagnostics.add("Auth", "Device pairing succeeded (expires in ${expiresInSec}s)")
                        return@withLock DeviceAuthPollResult.Success
                    }

                    val parsed = parseDevicePollError(respText, currentIntervalSec)
                    if (parsed is DeviceAuthPollResult.Failed) {
                        diagnostics.add("Auth", "Device pairing poll failed (${resp.code}): ${parsed.error}")
                    }
                    parsed
                }
            } catch (e: Exception) {
                diagnostics.add("Auth", "Device pairing poll network error: ${e.message}")
                DeviceAuthPollResult.Pending
            }
        }
    }

    fun logout() {
        synchronized(stateLock) {
            persistLocked(
                AuthSnapshot(
                    clientId = cached.clientId,
                    accessToken = null,
                    refreshToken = null,
                    expiresAtMs = 0L,
                    userName = null,
                    userProduct = null,
                    pendingCodeVerifier = null,
                    requiresReauth = false
                )
            )
        }
        diagnostics.add("Auth", "Logged out by user")
    }

    private fun JSONObject.optStringOrNull(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key, "").ifBlank { null }
    }

    companion object {
        const val KEYMASTER_CLIENT_ID = "65b708073fc0480ea92a077233ca87bd"
        const val REDIRECT_URI = "carspot://callback"
        private const val AUTH_URL = "https://accounts.spotify.com/authorize"
        private const val DEVICE_AUTH_URL = "https://accounts.spotify.com/oauth2/device/authorize"
        private const val TOKEN_URL = "https://accounts.spotify.com/api/token"
        private const val PREFS_NAME = "carspot_auth_prefs"
        private const val EXPIRY_SAFETY_MARGIN_MS = 5 * 60 * 1000L

        fun parseDeviceAuthResponse(json: String): DeviceAuthStart {
            val obj = JSONObject(json)
            val deviceCode = obj.getString("device_code")
            val userCode = obj.getString("user_code")
            val uri = obj.optString("verification_uri", "https://spotify.com/pair")
            val complete = obj.optString("verification_uri_complete", "$uri?code=$userCode")
            val expiresIn = obj.optInt("expires_in", 3600).coerceAtLeast(30)
            val interval = obj.optInt("interval", 5).coerceIn(2, 30)
            return DeviceAuthStart(
                deviceCode = deviceCode,
                userCode = userCode,
                verificationUri = uri,
                verificationUriComplete = complete,
                expiresInSec = expiresIn,
                intervalSec = interval
            )
        }

        fun parseDevicePollError(body: String, currentIntervalSec: Int): DeviceAuthPollResult {
            val obj = try {
                JSONObject(body)
            } catch (_: Exception) {
                return DeviceAuthPollResult.Failed(body.ifBlank { "Unexpected token error" })
            }
            val code = obj.optString("error", "")
            val desc = obj.optString("error_description", "")
            return when (code) {
                "authorization_pending" -> DeviceAuthPollResult.Pending
                "slow_down" -> DeviceAuthPollResult.SlowDown((currentIntervalSec + 5).coerceAtLeast(5))
                "access_denied" -> DeviceAuthPollResult.Failed("Pairing cancelled on Spotify")
                "expired_token" -> DeviceAuthPollResult.Failed("Pairing code expired — tap Pair again")
                else -> DeviceAuthPollResult.Failed(desc.ifBlank { code.ifBlank { "Pairing error" } })
            }
        }

        private const val SCOPES =
            "streaming user-read-email user-read-private user-read-playback-state " +
                "user-modify-playback-state user-read-currently-playing " +
                "playlist-read-private playlist-read-collaborative user-library-read"

        private const val KEY_CLIENT_ID = "client_id"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_EXPIRES_AT_MS = "expires_at_ms"
        private const val KEY_USER_NAME = "user_name"
        private const val KEY_USER_PRODUCT = "user_product"
        private const val KEY_PENDING_VERIFIER = "pending_code_verifier"
        private const val KEY_REQUIRES_REAUTH = "requires_reauth"
    }
}
