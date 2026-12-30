package com.ridechat.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Looper
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

enum class Band { GHZ_2_4, GHZ_5 }

/** EARBUDS is any headset with a microphone: Bluetooth, wired or USB. */
enum class AudioRoute { EARBUDS, PHONE }

enum class RidePhase { IDLE, CONNECTING, ACTIVE, RECONNECTING, LEAVING }

enum class AudioState { ACTIVE, NO_HEADSET, IN_CALL }

enum class RideError {
    INVALID_INVITE,
    PERMISSION_MISSING,
    WIFI_OFF,
    /** The phone could not create the group. The other band can still work. */
    GROUP_FAILED,
    RIDE_FULL,
    DIFFERENT_VERSION,
    ENDED_BY_HOST,
    /** Android did not allow the service to start, or the audio engine failed. */
    START_FAILED,
}

data class HostOptions @JvmOverloads constructor(
    val name: String,
    val band: Band = Band.GHZ_5,
    val route: AudioRoute = AudioRoute.EARBUDS,
    val logRide: Boolean = false,
)

data class JoinOptions @JvmOverloads constructor(
    val name: String,
    val invite: String,
    val route: AudioRoute = AudioRoute.EARBUDS,
    val logRide: Boolean = false,
)

/** [connected] is true while voice flows between this phone and the rider. */
data class Rider(val id: String, val name: String, val isHost: Boolean, val connected: Boolean)

data class RideState(
    val phase: RidePhase = RidePhase.IDLE,
    val isHost: Boolean = false,
    /** The text to show as a QR code. Only the host has it. */
    val invite: String? = null,
    /** The other riders. This phone's rider is not in the list. */
    val riders: List<Rider> = emptyList(),
    val muted: Boolean = false,
    val route: AudioRoute = AudioRoute.EARBUDS,
    val audio: AudioState = AudioState.ACTIVE,
    /** In phase IDLE, the reason that the last ride ended or did not start. */
    val error: RideError? = null,
)

fun interface RideListener {
    fun onRideState(state: RideState)
}

/** The whole public API. Call it on the main thread. Listeners run on the main thread. */
object RideVoice {
    /** Request these before [host] or [join]. The ride log also needs [LOG_PERMISSION]. */
    @JvmField
    val REQUIRED_PERMISSIONS: List<String> =
        listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.NEARBY_WIFI_DEVICES)
    const val LOG_PERMISSION: String = Manifest.permission.ACCESS_FINE_LOCATION

    @JvmStatic
    var state: RideState = RideState()
        private set

    private val listeners = CopyOnWriteArraySet<RideListener>()
    private var session: RideSession? = null

    @JvmStatic
    fun addListener(listener: RideListener) {
        listeners.add(listener)
        listener.onRideState(state)
    }

    @JvmStatic
    fun removeListener(listener: RideListener) {
        listeners.remove(listener)
    }

    /** Creates a ride. Call it from a visible screen, because Android blocks the microphone otherwise. */
    @JvmStatic
    fun host(context: Context, options: HostOptions) {
        start(context, RideConfig(options.name, Invite.create(), options.band, options.route, options.logRide))
    }

    /** Joins a ride. Call it from a visible screen, because Android blocks the microphone otherwise. */
    @JvmStatic
    fun join(context: Context, options: JoinOptions) {
        val invite = Invite.parse(options.invite)
        if (invite == null) {
            if (session == null) publish(RideState(error = RideError.INVALID_INVITE))
            return
        }
        start(context, RideConfig(options.name, invite, null, options.route, options.logRide))
    }

    @JvmStatic
    fun setMuted(muted: Boolean) {
        session?.setMuted(muted)
    }

    @JvmStatic
    fun setAudioRoute(route: AudioRoute) {
        session?.setRoute(route)
    }

    /** Leaves the ride. When the host leaves, the ride ends for everyone. */
    @JvmStatic
    fun leave() {
        session?.leave()
    }

    /** The ride logs on this phone, newest first. */
    @JvmStatic
    fun logFiles(context: Context): List<File> = RideLog.files(context)

    private fun start(context: Context, config: RideConfig) {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Call RideVoice on the main thread" }
        if (session != null) return
        val app = context.applicationContext
        val needed = if (config.logRide) REQUIRED_PERMISSIONS + LOG_PERMISSION else REQUIRED_PERMISSIONS
        val error = when {
            needed.any { app.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED } -> RideError.PERMISSION_MISSING
            !app.getSystemService(WifiManager::class.java).isWifiEnabled -> RideError.WIFI_OFF
            else -> null
        }
        if (error != null) {
            publish(RideState(error = error))
            return
        }
        val service = Intent(app, RideService::class.java).putExtra(RideService.EXTRA_LOG, config.logRide)
        val created = RideSession(app, config, ::publish) { reason ->
            session = null
            app.stopService(service)
            publish(RideState(error = reason))
        }
        session = created
        try {
            created.start()
            app.startForegroundService(service)
        } catch (failure: RuntimeException) {
            android.util.Log.e("RideVoice", "Could not start the ride", failure)
            created.finish(RideError.START_FAILED)
        }
    }

    internal fun serviceFailed() {
        session?.finish(RideError.START_FAILED)
    }

    private fun publish(next: RideState) {
        if (next == state) return
        state = next
        listeners.forEach { it.onRideState(next) }
    }
}
