package com.rliciotti.stardewfarmeditor

import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.app.ServiceCompat
import io.github.muntashirakon.adb.android.AdbMdns

class PairingService : Service() {

    companion object {
        const val NOTIF_ID = 4102
        const val ACTION_START = "com.rliciotti.stardewfarmeditor.PAIRING_START"
        const val ACTION_STOP = "com.rliciotti.stardewfarmeditor.PAIRING_STOP"
        const val KEY_PAIRING_CODE = "pairing_code"
        const val EXTRA_HOST = "extra_host"
        const val EXTRA_PORT = "extra_port"
    }

    private var pairingMdns: AdbMdns? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            AppLogger.log("PAIR_SVC", "Ricevuto ACTION_STOP")
            stopDiscovery()
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            AppLogger.log("PAIR_SVC", "Avvio PairingService in foreground")
            startForegroundShort(buildSearchingNotification())
            startDiscovery()
        } catch (t: Throwable) {
            AppLogger.logError("PAIR_SVC", "Errore avvio PairingService", t)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startForegroundShort(notification: android.app.Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, notification, type)
    }

    private fun startDiscovery() {
        stopDiscovery()
        try {
            pairingMdns = AdbMdns(this, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { hostAddress, port ->
                AppLogger.log("PAIR_SVC", "mDNS pairing trovato: host=${hostAddress?.hostAddress}, port=$port")
                if (hostAddress != null && port > 0) {
                    val host = hostAddress.hostAddress ?: "127.0.0.1"
                    showCodeInputNotification(host, port)
                }
            }
            pairingMdns?.start()
            AppLogger.log("PAIR_SVC", "mDNS discovery avviata per _adb-tls-pairing._tcp")
        } catch (t: Throwable) {
            AppLogger.logError("PAIR_SVC", "Errore avvio mDNS pairing", t)
        }
    }

    private fun stopDiscovery() {
        try {
            pairingMdns?.stop()
        } catch (_: Exception) {
        }
        pairingMdns = null
    }

    private fun buildSearchingNotification(): android.app.Notification {
        val stopIntent = Intent(this, PairingService::class.java).setAction(ACTION_STOP)
        val stopPi = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, StardewApp.PAIRING_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_app_mark)
            .setContentTitle("In attesa di Debug wireless...")
            .setContentText("Attiva Debug wireless e tocca «Abbina dispositivo con codice»")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, "Annulla", stopPi)
            .build()
    }

    private fun showCodeInputNotification(host: String, port: Int) {
        try {
            val remoteInput = RemoteInput.Builder(KEY_PAIRING_CODE)
                .setLabel("Codice a 6 cifre")
                .build()

            val replyIntent = Intent(this, PairingReceiver::class.java).apply {
                action = PairingReceiver.ACTION_SUBMIT_CODE
                putExtra(EXTRA_HOST, host)
                putExtra(EXTRA_PORT, port)
            }
            val mutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val replyPi = PendingIntent.getBroadcast(
                this, 2, replyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag
            )

            val action = NotificationCompat.Action.Builder(0, "Inserisci codice", replyPi)
                .addRemoteInput(remoteInput)
                .setAllowGeneratedReplies(false)
                .build()

            val notif = NotificationCompat.Builder(this, StardewApp.PAIRING_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_app_mark)
                .setContentTitle("Servizio di abbinamento trovato! (porta $port)")
                .setContentText("Tocca «Inserisci codice» e digita le 6 cifre mostrate a schermo")
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .addAction(action)
                .build()

            NotificationManagerCompat.from(this).notify(NOTIF_ID, notif)
        } catch (t: Throwable) {
            AppLogger.logError("PAIR_SVC", "Errore notifica inserimento codice", t)
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        AppLogger.log("PAIR_SVC", "shortService timeout raggiunto, arresto servizio")
        stopDiscovery()
        stopSelf()
    }

    override fun onDestroy() {
        stopDiscovery()
        super.onDestroy()
    }
}
