package com.carspot.player.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.carspot.player.CarSpotApp

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != "com.htc.intent.action.QUICKBOOT_POWERON" &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }

        val app = context.applicationContext as? CarSpotApp
        app?.diagnostics?.add("Boot", "Received $action; priming CarSpotifyService")

        val serviceIntent = Intent(context, CarSpotifyService::class.java).apply {
            this.action = CarSpotifyService.ACTION_BOOT_INIT
        }
        try {
            ContextCompat.startForegroundService(context, serviceIntent)
        } catch (e: Exception) {
            app?.diagnostics?.add("Boot", "Failed starting foreground service on boot: ${e.message}")
        }
    }
}
