package com.carspot.player.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.carspot.player.CarSpotApp
import com.carspot.player.R
import com.carspot.player.auth.SpotifyAuthManager
import com.carspot.player.databinding.ActivitySettingsBinding
import com.carspot.player.model.SpotifyDevice
import com.carspot.player.player.NativePlayerEngine
import com.carspot.player.service.CarSpotifyService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private val app: CarSpotApp by lazy { application as CarSpotApp }
    private var pairingJob: Job? = null
    private var activePairUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnCloseSettings.setOnClickListener { finish() }

        binding.btnPairSpotify.setOnClickListener { startDevicePairing() }
        binding.btnOpenPairUrl.setOnClickListener {
            val url = activePairUrl ?: "https://spotify.com/pair"
            openPairingUrl(url)
        }
        binding.btnCancelPair.setOnClickListener { cancelPairing("Pairing cancelled") }

        binding.btnDisconnectSpotify.setOnClickListener {
            cancelPairing(null)
            app.authManager.logout()
            app.playlistCache.clear()
            CarSpotifyService.startAction(this, CarSpotifyService.ACTION_LOGOUT)
            refreshUi()
            Toast.makeText(this, "Disconnected from Spotify", Toast.LENGTH_SHORT).show()
        }

        val saved = app.playbackStateStore.load()
        binding.switchAutoResume.isChecked = saved.autoResumeOnBoot
        binding.switchAutoResume.setOnCheckedChangeListener { _, isChecked ->
            app.playbackStateStore.update { it.copy(autoResumeOnBoot = isChecked) }
            app.diagnostics.add("Settings", "autoResumeOnBoot set to $isChecked")
            refreshDiagnostics()
        }

        binding.btnBatteryOptimization.setOnClickListener { requestBatteryOptimizationExemption() }
        binding.btnRefreshDevices.setOnClickListener { loadDevices() }
        binding.btnTestPlayPause.setOnClickListener {
            CarSpotifyService.startAction(this, CarSpotifyService.ACTION_PLAY_PAUSE)
        }
        binding.btnReconnectEngine.setOnClickListener {
            CarSpotifyService.startAction(this, CarSpotifyService.ACTION_RECONNECT)
            Toast.makeText(this, "Reconnecting native player…", Toast.LENGTH_SHORT).show()
        }

        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    override fun onDestroy() {
        pairingJob?.cancel()
        super.onDestroy()
    }

    private fun refreshUi() {
        val hasCreds = NativePlayerEngine.hasCachedCredentialsOnDisk(this)
        val loggedIn = app.authManager.isLoggedIn() || hasCreds
        val compatible = app.authManager.isNativeCompatibleAuth() || hasCreds
        val reauth = app.authManager.requiresReauth() || (app.authManager.isLoggedIn() && !compatible)
        val user = app.authManager.getUserName()
        val product = app.authManager.getUserProduct()
        val engineReady = CarSpotifyService.uiState.value.isConnected

        binding.tvAccountStatus.text = when {
            reauth -> "Pairing needed — tap Pair with Spotify for standalone audio"
            compatible && !user.isNullOrBlank() && engineReady ->
                "Connected: $user (${product ?: "premium"}) — Native Engine Ready"
            compatible && !user.isNullOrBlank() ->
                "Paired: $user (${product ?: "premium"})"
            hasCreds -> "Paired — Native Engine Credentials Saved"
            compatible -> "Paired (tokens saved persistently)"
            else -> "Not paired"
        }
        binding.btnDisconnectSpotify.isEnabled = loggedIn

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val ignoring = pm.isIgnoringBatteryOptimizations(packageName)
        binding.tvBatteryOptStatus.text = if (ignoring) {
            "Battery Optimization: Disabled (Good — service stays alive on cold boot)"
        } else {
            "Battery Optimization: Active (Tap below to allow reliable cold-boot steering keys)"
        }
        binding.tvBatteryOptStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (ignoring) R.color.spotify_green else R.color.status_warning
            )
        )

        val saved = app.playbackStateStore.load()
        binding.tvSelectedDevice.text = if (saved.preferredDeviceId.isNullOrBlank()) {
            "Current: Built-in CarSpot Native Engine (Standalone)"
        } else {
            "Current: External Connect ID ${saved.preferredDeviceId}"
        }

        refreshDiagnostics()
    }

    private fun startDevicePairing() {
        pairingJob?.cancel()
        binding.btnPairSpotify.isEnabled = false
        binding.layoutPairingPanel.visibility = View.VISIBLE
        binding.tvPairCode.text = "……"
        binding.tvPairStatus.text = "Requesting pairing code from Spotify…"

        pairingJob = lifecycleScope.launch {
            val startRes = app.authManager.startDeviceAuthorization()
            if (startRes.isFailure) {
                val msg = startRes.exceptionOrNull()?.message ?: "Unable to start pairing"
                binding.layoutPairingPanel.visibility = View.GONE
                binding.btnPairSpotify.isEnabled = true
                Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_LONG).show()
                refreshDiagnostics()
                return@launch
            }

            val auth = startRes.getOrThrow()
            activePairUrl = auth.verificationUriComplete
            binding.tvPairCode.text = auth.userCode
            binding.tvPairStatus.text =
                "Go to ${auth.verificationUri} on your phone and enter this code (or tap Open below). Waiting for approval…"
            refreshDiagnostics()

            var intervalSec = auth.intervalSec
            val deadlineMs = System.currentTimeMillis() + (auth.expiresInSec * 1000L)

            while (isActive && System.currentTimeMillis() < deadlineMs) {
                delay(intervalSec * 1000L)
                if (!isActive) break

                when (val poll = app.authManager.pollDeviceAuthorization(auth.deviceCode, intervalSec)) {
                    SpotifyAuthManager.DeviceAuthPollResult.Pending -> Unit
                    is SpotifyAuthManager.DeviceAuthPollResult.SlowDown -> {
                        intervalSec = poll.nextIntervalSec
                    }
                    SpotifyAuthManager.DeviceAuthPollResult.Success -> {
                        binding.layoutPairingPanel.visibility = View.GONE
                        binding.btnPairSpotify.isEnabled = true
                        app.playbackStateStore.update { it.copy(preferredDeviceId = null) }
                        app.apiClient.getCurrentUser().onSuccess { (name, product) ->
                            app.authManager.updateUserProfile(name, product)
                        }
                        CarSpotifyService.startAction(
                            this@SettingsActivity,
                            CarSpotifyService.ACTION_RECONNECT
                        )
                        refreshUi()
                        Toast.makeText(
                            this@SettingsActivity,
                            "Spotify paired! Starting native player…",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@launch
                    }
                    is SpotifyAuthManager.DeviceAuthPollResult.Failed -> {
                        binding.tvPairStatus.text = poll.error
                        binding.btnPairSpotify.isEnabled = true
                        refreshDiagnostics()
                        Toast.makeText(this@SettingsActivity, poll.error, Toast.LENGTH_LONG).show()
                        return@launch
                    }
                }
            }

            if (isActive) {
                cancelPairing("Pairing code expired — tap Pair with Spotify to try again")
            }
        }
    }

    private fun cancelPairing(statusToast: String?) {
        pairingJob?.cancel()
        pairingJob = null
        activePairUrl = null
        binding.layoutPairingPanel.visibility = View.GONE
        binding.btnPairSpotify.isEnabled = true
        if (!statusToast.isNullOrBlank()) {
            Toast.makeText(this, statusToast, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openPairingUrl(url: String) {
        val uri = Uri.parse(url)
        try {
            CustomTabsIntent.Builder().build().launchUrl(this, uri)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (e: Exception) {
                Toast.makeText(
                    this,
                    "No browser on Tbox — open spotify.com/pair on your phone: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun requestBatteryOptimizationExemption() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "Already exempted from battery optimization", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    private fun loadDevices() {
        if (!app.authManager.isLoggedIn()) {
            Toast.makeText(this, "Pair Spotify first", Toast.LENGTH_SHORT).show()
            return
        }
        binding.btnRefreshDevices.isEnabled = false
        lifecycleScope.launch {
            val result = app.apiClient.getDevices()
            binding.btnRefreshDevices.isEnabled = true
            result.onSuccess { devices ->
                renderDeviceButtons(devices)
            }.onFailure { err ->
                Toast.makeText(this@SettingsActivity, "Devices error: ${err.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun renderDeviceButtons(devices: List<SpotifyDevice>) {
        binding.layoutDevicesList.removeAllViews()
        val marginPx = (6 * resources.displayMetrics.density).toInt()
        val ownDeviceId = NativePlayerEngine.getOrCreateDeviceId(this)

        fun addDeviceButton(label: String, deviceId: String?) {
            val btn = Button(this).apply {
                text = label
                isAllCaps = false
                setBackgroundColor(ContextCompat.getColor(this@SettingsActivity, R.color.bg_surface_elevated))
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (48 * resources.displayMetrics.density).toInt()
                ).apply { topMargin = marginPx }
                setOnClickListener {
                    app.playbackStateStore.update { it.copy(preferredDeviceId = deviceId) }
                    CarSpotifyService.startAction(this@SettingsActivity, CarSpotifyService.ACTION_RECONNECT)
                    refreshUi()
                    Toast.makeText(this@SettingsActivity, "Selected: $label", Toast.LENGTH_SHORT).show()
                }
            }
            binding.layoutDevicesList.addView(btn)
        }

        addDeviceButton("Built-in CarSpot Native Engine (Standalone)", null)
        devices
            .filterNot { dev ->
                dev.id == ownDeviceId ||
                    dev.name.equals(NativePlayerEngine.DEFAULT_DEVICE_NAME, ignoreCase = true)
            }
            .forEach { dev ->
                val tag = if (dev.isActive) " [Active]" else ""
                addDeviceButton("${dev.name} (${dev.type})$tag", dev.id)
            }
    }

    private fun refreshDiagnostics() {
        val ui = CarSpotifyService.uiState.value
        val saved = app.playbackStateStore.load()
        val summary = buildString {
            appendLine(
                "Logged In: ${app.authManager.isLoggedIn()} | NativeCreds: ${
                    NativePlayerEngine.hasCachedCredentialsOnDisk(this@SettingsActivity)
                } | Reauth Needed: ${app.authManager.requiresReauth()}"
            )
            appendLine("Engine: ${ui.engineStatus}")
            appendLine("Active Device ID: ${ui.activeDeviceId ?: "none"}")
            appendLine("Saved Track: ${saved.trackName ?: "none"} @ ${saved.positionMs}ms")
            appendLine("Saved Context: ${saved.contextName ?: saved.contextUri ?: "none"}")
            appendLine("---")
            append(app.diagnostics.snapshot())
        }
        binding.tvDiagnostics.text = summary
    }
}
