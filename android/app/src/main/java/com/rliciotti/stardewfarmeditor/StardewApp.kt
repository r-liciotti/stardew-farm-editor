package com.rliciotti.stardewfarmeditor

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

class StardewApp : Application() {

    companion object {
        const val PAIRING_CHANNEL_ID = "stardew_adb_pairing"
    }

    override fun onCreate() {
        super.onCreate()
        AppLogger.init(this)
        AppLogger.installCrashHandler()
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                PAIRING_CHANNEL_ID,
                "Abbinamento accesso salvataggi",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Notifica interattiva per inserire il codice di abbinamento Debug wireless (6 cifre)"
                enableVibration(true)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }
}
