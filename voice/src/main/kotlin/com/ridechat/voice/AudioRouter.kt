package com.ridechat.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.util.Log

/** Sends voice to the earbuds or the phone, and pauses it for calls and lost earbuds. Use it on the main thread. */
internal class AudioRouter(
    private val context: Context,
    route: AudioRoute,
    private val onChange: (AudioRules) -> Unit,
) {
    var rules = AudioRules(route)
        private set

    private val handler = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private var started = false
    private var tones: ToneGenerator? = null

    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        .setOnAudioFocusChangeListener({ change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> update(rules.copy(focusLost = true))
                AudioManager.AUDIOFOCUS_GAIN -> regained()
                // A music app that starts takes the focus for good. The ride continues.
                else -> Unit
            }
        }, handler)
        .build()

    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = applyRoute()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = applyRoute()
    }
    private val deviceChanged = AudioManager.OnCommunicationDeviceChangedListener { applyRoute() }
    private val modeChanged = AudioManager.OnModeChangedListener { mode ->
        val inCall = mode in CALL_MODES
        if (rules.inCall && !inCall) {
            update(rules.copy(inCall = false))
            requestFocus()
            regained()
        } else {
            update(rules.copy(inCall = inCall))
        }
    }
    private val recheck = Runnable { applyRoute() }

    fun start() {
        started = true
        update(rules.copy(inCall = audio.mode in CALL_MODES))
        audio.addOnModeChangedListener(context.mainExecutor, modeChanged)
        audio.addOnCommunicationDeviceChangedListener(context.mainExecutor, deviceChanged)
        audio.registerAudioDeviceCallback(devices, handler)
        requestFocus()
        regained()
        // Without earbuds nothing changed above, and the rider still has to see why there is no voice.
        onChange(rules)
    }

    fun stop() {
        if (!started) return
        started = false
        handler.removeCallbacksAndMessages(null)
        audio.removeOnModeChangedListener(modeChanged)
        audio.removeOnCommunicationDeviceChangedListener(deviceChanged)
        audio.unregisterAudioDeviceCallback(devices)
        audio.clearCommunicationDevice()
        audio.mode = AudioManager.MODE_NORMAL
        audio.abandonAudioFocusRequest(focus)
        tones?.release()
        tones = null
    }

    fun setRoute(route: AudioRoute) {
        if (route == rules.route) return
        update(rules.copy(route = route, deviceReady = false))
        applyRoute()
    }

    fun setMuted(muted: Boolean) = update(rules.copy(muted = muted))

    fun playReturned() = tone(ToneGenerator.TONE_PROP_ACK)

    fun playDropped() = tone(ToneGenerator.TONE_PROP_NACK)

    private fun tone(tone: Int) {
        if (!rules.play) return
        try {
            val generator = tones ?: ToneGenerator(AudioManager.STREAM_VOICE_CALL, TONE_VOLUME).also { tones = it }
            generator.startTone(tone, TONE_MS)
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not play a tone", error)
        }
    }

    private fun requestFocus() {
        val granted = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        // Android refuses the focus during a phone call. The mode listener asks again after the call.
        update(rules.copy(focusLost = !granted && rules.inCall))
    }

    private fun regained() {
        if (!started) return
        update(rules.copy(focusLost = false))
        if (!rules.inCall) audio.mode = AudioManager.MODE_IN_COMMUNICATION
        applyRoute()
    }

    /** Selects the wanted device. Voice stays silent until Android confirms that it is in use. */
    private fun applyRoute() {
        if (!started) return
        handler.removeCallbacks(recheck)
        val wanted = audio.availableCommunicationDevices
            .filter { it.type in typesFor(rules.route) }
            .minByOrNull { typesFor(rules.route).indexOf(it.type) }
        val current = audio.communicationDevice
        when {
            wanted == null -> {
                update(rules.copy(deviceReady = false))
                if (current != null && rules.route == AudioRoute.EARBUDS) audio.clearCommunicationDevice()
            }
            current?.id == wanted.id -> update(rules.copy(deviceReady = true))
            else -> {
                update(rules.copy(deviceReady = false))
                if (!rules.inCall) {
                    try {
                        audio.setCommunicationDevice(wanted)
                    } catch (error: IllegalArgumentException) {
                        Log.w(TAG, "The audio device went away", error)
                    }
                }
                handler.postDelayed(recheck, RECHECK_MS)
            }
        }
    }

    private fun update(next: AudioRules) {
        if (next == rules) return
        rules = next
        onChange(next)
    }

    private companion object {
        const val TAG = "RideAudio"
        const val RECHECK_MS = 1_000L
        const val TONE_MS = 300
        const val TONE_VOLUME = 80
        val CALL_MODES = setOf(
            AudioManager.MODE_RINGTONE,
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_CALL_SCREENING,
        )
        val HEADSETS = listOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
        )
        val PHONE = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)

        fun typesFor(route: AudioRoute) = if (route == AudioRoute.EARBUDS) HEADSETS else PHONE
    }
}
