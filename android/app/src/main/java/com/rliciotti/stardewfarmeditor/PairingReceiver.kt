package com.rliciotti.stardewfarmeditor

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class PairingReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_SUBMIT_CODE = "com.rliciotti.stardewfarmeditor.ACTION_SUBMIT_CODE"
        const val RESULT_NOTIF_ID = 4103
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_SUBMIT_CODE) return
        val results = RemoteInput.getResultsFromIntent(intent) ?: return
        val code = results.getCharSequence(PairingService.KEY_PAIRING_CODE)?.toString()?.trim() ?: return
        val host = intent.getStringExtra(PairingService.EXTRA_HOST) ?: "127.0.0.1"
        val port = intent.getIntExtra(PairingService.EXTRA_PORT, -1)
        if (port <= 0) return

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val res = AdbSaveRepository.pairAndConnect(context.applicationContext, host, port, code)
                val ok = res.optBoolean("ok", false)
                val openAppIntent = Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                val openPi = PendingIntent.getActivity(
                    context, 3, openAppIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val notif = NotificationCompat.Builder(context, StardewApp.PAIRING_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_app_mark)
                    .setContentTitle(if (ok) "Abbinamento riuscito!" else "Abbinamento non riuscito")
                    .setContentText(
                        if (ok) "Accesso automatico ai salvataggi attivo. Tocca per tornare all'editor."
                        else (res.optString("error").ifBlank { "Codice errato o scaduto. Riprova." })
                    )
                    .setContentIntent(openPi)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .build()

                try {
                    NotificationManagerCompat.from(context).notify(RESULT_NOTIF_ID, notif)
                } catch (_: SecurityException) {
                }

                context.startService(
                    Intent(context, PairingService::class.java).setAction(PairingService.ACTION_STOP)
                )
            } finally {
                pendingResult.finish()
            }
        }
    }
}
