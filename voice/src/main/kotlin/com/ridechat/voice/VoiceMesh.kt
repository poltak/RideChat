package com.ridechat.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.NetworkMonitor
import org.webrtc.NetworkMonitorAutoDetect
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.net.Inet4Address

internal data class PeerStats(val received: Long, val lost: Long, val jitterMs: Double, val roundTripMs: Double)

/**
 * One WebRTC voice connection to each other rider. The rider who joins sends the offers. The side that sent the
 * offer also starts again when the connection fails. All calls and callbacks use the main thread.
 */
internal class VoiceMesh(
    context: Context,
    private val selfId: String,
    private val send: (Message.Peer) -> Unit,
    private val onConnection: (riderId: String, connected: Boolean) -> Unit,
) {
    /** This phone's address in the Wi-Fi Direct group. WebRTC may only use this network. */
    var groupAddress: Inet4Address? = null

    private val handler = Handler(Looper.getMainLooper())
    private val audioDevice: JavaAudioDeviceModule
    private val factory: PeerConnectionFactory
    private val microphone: AudioTrack
    private val peers = HashMap<String, Peer>()
    private var released = false

    init {
        // WebRTC ignores Wi-Fi Direct unless this is set before it starts.
        NetworkMonitorAutoDetect.setIncludeWifiDirect(true)
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions(),
        )
        // Otherwise WebRTC starts to watch networks at its first connection, which then misses the Wi-Fi Direct group.
        NetworkMonitor.getInstance().startMonitoring(context, "")
        audioDevice = JavaAudioDeviceModule.builder(context).createAudioDeviceModule()
        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audioDevice)
            .setOptions(
                PeerConnectionFactory.Options().apply {
                    networkIgnoreMask = PeerConnectionFactory.Options.ADAPTER_TYPE_CELLULAR or
                        PeerConnectionFactory.Options.ADAPTER_TYPE_VPN or
                        PeerConnectionFactory.Options.ADAPTER_TYPE_LOOPBACK
                },
            )
            .createPeerConnectionFactory()
        microphone = factory.createAudioTrack("voice", factory.createAudioSource(MediaConstraints()))
    }

    fun setAudio(send: Boolean, play: Boolean) {
        microphone.setEnabled(send)
        audioDevice.setMicrophoneMute(!send)
        audioDevice.setSpeakerMute(!play)
    }

    fun isConnected(riderId: String) = peers[riderId]?.connected == true

    /** Offers a new connection, unless voice to this rider already works. */
    fun connect(riderId: String) {
        if (isConnected(riderId)) return
        val peer = replace(riderId, Message.newId(), offered = true)
        peer.connection.createOffer(
            peer.describe { offer ->
                // Send first, so that the offer always arrives before its candidates.
                peer.send(Message.Peer.Kind.OFFER, offer.description)
                peer.connection.setLocalDescription(peer.applied {}, offer)
            },
            MediaConstraints(),
        )
        // The other rider can be offline, or a message can be lost with the Wi-Fi link.
        handler.postDelayed(peer.retry, RETRY_MS)
    }

    fun receive(message: Message.Peer) {
        when (message.kind) {
            Message.Peer.Kind.OFFER -> answer(message)
            Message.Peer.Kind.ANSWER -> current(message)?.let { peer ->
                val answer = SessionDescription(SessionDescription.Type.ANSWER, message.text)
                peer.connection.setRemoteDescription(peer.applied { peer.remoteReady() }, answer)
            }
            Message.Peer.Kind.CANDIDATE -> {
                val candidate = IceCandidate(message.mid, message.line, message.text)
                if (inGroup(candidate)) current(message)?.add(candidate)
            }
        }
    }

    fun remove(riderId: String) {
        peers.remove(riderId)?.close()
    }

    fun closeAll() {
        peers.keys.toList().forEach(::remove)
    }

    fun stats(riderId: String, done: (PeerStats) -> Unit) {
        val peer = peers[riderId]?.takeIf { it.connected } ?: return
        peer.connection.getStats { report ->
            val inbound = report.statsMap.values.firstOrNull { it.type == "inbound-rtp" }?.members ?: return@getStats
            val roundTrip = report.statsMap.values
                .firstOrNull { it.type == "candidate-pair" && it.members["nominated"] == true }
                ?.members?.get("currentRoundTripTime")
            fun number(value: Any?) = (value as? Number)?.toDouble() ?: 0.0
            val stats = PeerStats(
                received = number(inbound["packetsReceived"]).toLong(),
                lost = number(inbound["packetsLost"]).toLong(),
                jitterMs = number(inbound["jitter"]) * 1000,
                roundTripMs = number(roundTrip) * 1000,
            )
            handler.post { if (!released) done(stats) }
        }
    }

    fun release() {
        if (released) return
        closeAll()
        released = true
        handler.removeCallbacksAndMessages(null)
        microphone.dispose()
        factory.dispose()
        audioDevice.release()
        NetworkMonitor.getInstance().stopMonitoring()
    }

    private fun answer(message: Message.Peer) {
        val rider = message.from
        val existing = peers[rider]
        // Both riders offered at the same time. The rider with the lower ID keeps their offer.
        if (existing != null && existing.offered && !existing.connected && !existing.answered && selfId < rider) return
        val peer = replace(rider, message.link, offered = false)
        val offer = SessionDescription(SessionDescription.Type.OFFER, message.text)
        peer.connection.setRemoteDescription(
            peer.applied {
                peer.remoteReady()
                peer.connection.createAnswer(
                    peer.describe { answer ->
                        peer.send(Message.Peer.Kind.ANSWER, answer.description)
                        peer.connection.setLocalDescription(peer.applied {}, answer)
                    },
                    MediaConstraints(),
                )
            },
            offer,
        )
    }

    private fun replace(riderId: String, link: String, offered: Boolean): Peer {
        remove(riderId)
        return Peer(riderId, link, offered).also { peers[riderId] = it }
    }

    private fun current(message: Message.Peer) = peers[message.from]?.takeIf { it.link == message.link }

    /** True when the candidate's address is in the ride's Wi-Fi Direct network, which is always a /24. */
    private fun inGroup(candidate: IceCandidate): Boolean {
        val own = groupAddress?.hostAddress ?: return false
        return sameNetwork(own, candidate.sdp)
    }

    private inner class Peer(val riderId: String, val link: String, val offered: Boolean) : PeerConnection.Observer {
        var connected = false
            private set
        var answered = false
        private var closed = false
        private var hasRemote = false
        private val waiting = ArrayList<IceCandidate>()
        val retry = Runnable { if (!closed && !connected) connect(riderId) }

        val connection: PeerConnection = checkNotNull(
            factory.createPeerConnection(
                PeerConnection.RTCConfiguration(emptyList()).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                    tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
                    continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                },
                this,
            ),
        ) { "WebRTC did not create a connection" }

        init {
            connection.addTrack(microphone)
        }

        fun send(kind: Message.Peer.Kind, text: String, mid: String = "", line: Int = 0) =
            send(Message.Peer(kind, selfId, riderId, link, text, mid, line))

        /** WebRTC refuses candidates until it has the other side's description. */
        fun add(candidate: IceCandidate) {
            if (hasRemote) connection.addIceCandidate(candidate) else waiting += candidate
        }

        fun remoteReady() {
            answered = true
            hasRemote = true
            waiting.forEach(connection::addIceCandidate)
            waiting.clear()
        }

        fun close() {
            if (closed) return
            closed = true
            handler.removeCallbacks(retry)
            connection.dispose()
            changeConnected(false)
        }

        private fun changeConnected(value: Boolean) {
            if (connected == value) return
            connected = value
            onConnection(riderId, value)
        }

        /** Runs [action] on the main thread, unless this connection was replaced meanwhile. */
        private fun onMain(action: () -> Unit) {
            handler.post { if (!closed) action() }
        }

        fun describe(done: (SessionDescription) -> Unit) = object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) = onMain { done(description) }
            override fun onCreateFailure(error: String?) = failed(error)
            override fun onSetSuccess() = Unit
            override fun onSetFailure(error: String?) = Unit
        }

        fun applied(done: () -> Unit) = object : SdpObserver {
            override fun onSetSuccess() = onMain(done)
            override fun onSetFailure(error: String?) = failed(error)
            override fun onCreateSuccess(description: SessionDescription?) = Unit
            override fun onCreateFailure(error: String?) = Unit
        }

        private fun failed(error: String?) {
            Log.w(TAG, "WebRTC setup failed: $error")
        }

        override fun onIceCandidate(candidate: IceCandidate) = onMain {
            if (inGroup(candidate)) {
                send(Message.Peer.Kind.CANDIDATE, candidate.sdp, candidate.sdpMid.orEmpty(), candidate.sdpMLineIndex)
            }
        }

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) = onMain {
            Log.i(TAG, "Voice link to $riderId: $state")
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> changeConnected(true)
                PeerConnection.PeerConnectionState.DISCONNECTED -> changeConnected(false)
                PeerConnection.PeerConnectionState.FAILED -> {
                    changeConnected(false)
                    if (offered) connect(riderId)
                }
                else -> Unit
            }
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
        override fun onAddStream(stream: MediaStream?) = Unit
        override fun onRemoveStream(stream: MediaStream?) = Unit
        override fun onDataChannel(channel: DataChannel?) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
    }

    companion object {
        private const val TAG = "RideMesh"
        private const val RETRY_MS = 5_000L

        /** Compares the first three parts of [own] with the address field of a candidate line. */
        fun sameNetwork(own: String, candidate: String): Boolean {
            val address = candidate.split(' ').getOrNull(4) ?: return false
            return address.count { it == '.' } == 3 &&
                address.substringBeforeLast('.') == own.substringBeforeLast('.')
        }
    }
}
