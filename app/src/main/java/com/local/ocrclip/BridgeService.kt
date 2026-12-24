package com.local.ocrclip

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import java.net.BindException

/**
 * Keeps [AnkiBridge] running while its switch is on. A foreground service of its own rather than part of [OcrService],
 * so a tablet that's only used for reading doesn't need the accessibility service, and the hotkeys don't depend on it.
 */
class BridgeService : Service() {
    private var bridge: AnkiBridge? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION, notification()) // due within seconds of the start, even when it stops right away
        if (!Prefs(this).ankiBridge) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (bridge == null) {
            val new = AnkiBridge(applicationContext)
            try {
                new.start()
                bridge = new
                report(State.ON)
            } catch (e: Exception) {
                Log.w("AnkiBridge", "start", e)
                report(if (e is BindException) State.PORT_TAKEN else State.FAILED)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        bridge?.let {
            it.stop()
            report(State.OFF)
        }
        super.onDestroy()
    }

    private fun report(new: State) {
        state = new
        changed?.invoke()
    }

    private fun notification(): Notification {
        val channel = NotificationChannel(CHANNEL, "Cards from Satori", NotificationManager.IMPORTANCE_MIN)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_book)
            .setContentTitle("Satori can add cards to AnkiDroid")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    enum class State { OFF, ON, PORT_TAKEN, FAILED }

    companion object {
        private const val CHANNEL = "bridge"
        private const val NOTIFICATION = 1

        @Volatile
        var state = State.OFF
            private set

        /** Tells the settings screen that's showing about a new [state]. Called on the main thread. */
        var changed: (() -> Unit)? = null

        /** Starts or stops the service to match its switch. While that's off, nothing here runs. */
        fun sync(context: Context) {
            val intent = Intent(context, BridgeService::class.java)
            if (Prefs(context).ankiBridge) {
                // Android refuses this from the background, except after boot and an update.
                runCatching { context.startForegroundService(intent) }.onFailure { Log.w("AnkiBridge", "service", it) }
            } else {
                context.stopService(intent)
                state = State.OFF
            }
        }
    }
}
