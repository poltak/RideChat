package com.ridechat.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import java.io.IOException
import java.util.concurrent.Executor

/** [band] is null for a member. */
internal data class RideConfig(
    val name: String,
    val invite: Invite,
    val band: Band?,
    val route: AudioRoute,
    val logRide: Boolean,
) {
    val isHost get() = band != null
}

/** One ride, from start to leave. It joins the Wi-Fi group, signalling, voice and audio. Use it on the main thread. */
internal class RideSession(
    private val context: Context,
    private val config: RideConfig,
    private val publish: (RideState) -> Unit,
    private val onFinished: (RideError?) -> Unit,
) : WifiGroup.Listener, Signalling.Listener {
    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executor { handler.post(it) }
    // The ID stays the same for the whole ride, so that a rejoin replaces the old entry.
    private val self = RosterEntry(Message.newId(), Message.cleanName(config.name), config.isHost, online = true)

    private var state = RideState(
        phase = RidePhase.CONNECTING,
        isHost = config.isHost,
        invite = if (config.isHost) config.invite.toString() else null,
        route = config.route,
    )
    private var roster = emptyList<RosterEntry>()
    private val heard = HashSet<String>()
    private var link: WifiGroup.Link? = null
    private var finished = false

    private val group = WifiGroup(context, config.invite, config.band, this)
    private val audio = AudioRouter(context, config.route, ::audioChanged)
    private var mesh: VoiceMesh? = null
    private var signalling: Signalling? = null
    private var log: RideLog? = null
    private val wakeLock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RideChat:ride")

    fun start() {
        update(state)
        @Suppress("WakelockTimeout") // A ride has no fixed length. finish() always releases it.
        wakeLock.acquire()
        mesh = VoiceMesh(context, self.id, { signalling?.send(it) }, ::voiceChanged).also {
            it.setAudio(send = false, play = false)
        }
        audio.start()
        if (config.logRide) log = RideLog(context, self).also { it.start(::logPeers) }
        group.start()
    }

    fun setMuted(muted: Boolean) {
        if (finished) return
        audio.setMuted(muted)
        update(state.copy(muted = muted))
    }

    fun setRoute(route: AudioRoute) {
        if (!finished) audio.setRoute(route)
    }

    fun leave() {
        if (finished || state.phase == RidePhase.LEAVING) return
        update(state.copy(phase = RidePhase.LEAVING))
        mesh?.setAudio(send = false, play = false)
        signalling?.leave()
        signalling = null
        // The goodbye needs the Wi-Fi link for a moment longer.
        handler.postDelayed({ finish(null) }, GOODBYE_MS)
    }

    fun finish(reason: RideError?) {
        if (finished) return
        finished = true
        handler.removeCallbacksAndMessages(null)
        signalling?.close()
        group.close()
        log?.close()
        mesh?.release()
        audio.stop()
        if (wakeLock.isHeld) wakeLock.release()
        onFinished(reason)
    }

    // Wi-Fi Direct group

    override fun onGroupUp(link: WifiGroup.Link) {
        if (!running()) return
        // A new address needs new sockets and voice links.
        if (this.link != null) onGroupDown()
        this.link = link
        mesh?.groupAddress = link.local
        update(state.copy(error = null))
        openSignalling(link)
    }

    override fun onGroupDown() {
        if (!running()) return
        link = null
        signalling?.close()
        signalling = null
        mesh?.closeAll()
        mesh?.groupAddress = null
        if (state.phase == RidePhase.ACTIVE) update(state.copy(phase = RidePhase.RECONNECTING))
    }

    override fun onWifiEnabled(enabled: Boolean) {
        if (running()) update(state.copy(error = if (enabled) null else RideError.WIFI_OFF))
    }

    override fun onHostFailed() = finish(RideError.GROUP_FAILED)

    private fun openSignalling(link: WifiGroup.Link) {
        if (!running() || this.link != link) return
        if (!config.isHost) {
            val hello = Message.Hello(Message.VERSION, self.id, self.name)
            signalling = SignalMember(hello, link.host, SignalHost.PORT, executor, ::later, this).also { it.start() }
            return
        }
        try {
            signalling = SignalHost(self, link.local, SignalHost.PORT, executor, this).also { it.start() }
            update(state.copy(phase = RidePhase.ACTIVE))
        } catch (error: IOException) {
            Log.w(TAG, "Could not open the ride's port", error)
            later(PORT_RETRY_MS) { openSignalling(link) }
        }
    }

    private fun later(delayMs: Long, action: () -> Unit) {
        handler.postDelayed(action, delayMs)
    }

    // Signalling

    override fun onWelcome(riders: List<RosterEntry>) {
        if (!running()) return
        update(state.copy(phase = RidePhase.ACTIVE))
        onRoster(riders)
        riders.filter { it.online && it.id != self.id }.forEach { mesh?.connect(it.id) }
    }

    override fun onRoster(riders: List<RosterEntry>) {
        if (!running()) return
        val gone = roster.map { it.id } - riders.map { it.id }.toSet()
        roster = riders
        heard -= gone.toSet()
        gone.forEach { mesh?.remove(it) }
        updateRiders()
    }

    override fun onPeerMessage(message: Message.Peer) {
        if (running()) mesh?.receive(message)
    }

    override fun onRefused(reason: Message.Refused.Reason) = finish(
        when (reason) {
            Message.Refused.Reason.FULL -> RideError.RIDE_FULL
            Message.Refused.Reason.VERSION -> RideError.DIFFERENT_VERSION
        },
    )

    override fun onEnded() = finish(RideError.ENDED_BY_HOST)

    // Voice and audio

    private fun voiceChanged(riderId: String, connected: Boolean) {
        if (!running()) return
        if (connected) {
            heard += riderId
            audio.playReturned()
        } else if (riderId in heard) {
            // A rider who left on purpose is no longer in `heard`.
            audio.playDropped()
        }
        updateRiders()
    }

    private fun audioChanged(rules: AudioRules) {
        if (!running()) return
        mesh?.setAudio(rules.send, rules.play)
        update(state.copy(route = rules.route, audio = rules.state))
    }

    private fun logPeers(write: (RosterEntry, PeerStats) -> Unit) {
        roster.forEach { rider -> mesh?.stats(rider.id) { write(rider, it) } }
    }

    private fun updateRiders() {
        val riders = roster.filter { it.id != self.id }
            .map { Rider(it.id, it.name, it.isHost, mesh?.isConnected(it.id) == true) }
        update(state.copy(riders = riders))
    }

    private fun running() = !finished && state.phase != RidePhase.LEAVING

    private fun update(next: RideState) {
        if (finished) return
        log?.frequencyMhz = link?.frequencyMhz ?: 0
        state = next
        publish(next)
    }

    private companion object {
        const val TAG = "RideSession"
        const val GOODBYE_MS = 500L
        const val PORT_RETRY_MS = 1_000L
    }
}
