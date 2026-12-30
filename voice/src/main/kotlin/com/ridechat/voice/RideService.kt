package com.ridechat.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.IBinder
import android.util.Log

/** Keeps the microphone and Wi-Fi alive while the screen is locked, and shows the ride's notification. */
internal class RideService : Service() {
    private var foreground = false
    private val listener = RideListener { state ->
        if (foreground && state.phase != RidePhase.IDLE) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(state))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.ride_voice_channel), NotificationManager.IMPORTANCE_LOW),
        )
        RideVoice.addListener(listener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_MUTE -> RideVoice.setMuted(!RideVoice.state.muted)
            ACTION_LEAVE -> RideVoice.leave()
            else -> startForeground(intent?.getBooleanExtra(EXTRA_LOG, false) == true)
        }
        // After the process dies there is no ride to continue.
        if (RideVoice.state.phase == RidePhase.IDLE) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        RideVoice.removeListener(listener)
    }

    private fun startForeground(log: Boolean) {
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
            if (log) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        try {
            startForeground(NOTIFICATION, notification(RideVoice.state), types)
            foreground = true
        } catch (error: RuntimeException) {
            // Android throws when the app is no longer visible or a permission was removed.
            Log.e("RideService", "Could not start in the foreground", error)
            RideVoice.serviceFailed()
            stopSelf()
        }
    }

    private fun notification(state: RideState): Notification {
        val connected = state.riders.count { it.connected }
        val status = when {
            state.phase == RidePhase.RECONNECTING -> getString(R.string.ride_voice_reconnecting)
            state.phase == RidePhase.CONNECTING -> getString(R.string.ride_voice_connecting)
            state.audio == AudioState.IN_CALL -> getString(R.string.ride_voice_in_call)
            state.audio == AudioState.NO_HEADSET -> getString(R.string.ride_voice_no_headset)
            connected == 0 -> getString(R.string.ride_voice_waiting)
            else -> resources.getQuantityString(R.plurals.ride_voice_connected, connected, connected)
        }
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ride_voice_mic)
            .setContentTitle(getString(R.string.ride_voice_channel))
            .setContentText(if (state.muted) getString(R.string.ride_voice_muted, status) else status)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(action(ACTION_MUTE, if (state.muted) R.string.ride_voice_unmute else R.string.ride_voice_mute))
            .addAction(action(ACTION_LEAVE, R.string.ride_voice_leave))
            .build()
    }

    private fun action(name: String, label: Int): Notification.Action {
        val intent = Intent(this, RideService::class.java).setAction(name)
        val pending = PendingIntent.getService(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ride_voice_mic), getString(label), pending,
        ).build()
    }

    companion object {
        const val EXTRA_LOG = "log"
        private const val ACTION_MUTE = "com.ridechat.voice.MUTE"
        private const val ACTION_LEAVE = "com.ridechat.voice.LEAVE"
        private const val CHANNEL = "ride_voice"
        private const val NOTIFICATION = 7301
    }
}
