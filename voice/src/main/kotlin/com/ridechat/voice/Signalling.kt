package com.ridechat.voice

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executor
import kotlin.concurrent.thread

/** Carries messages between riders. Calls must run on the executor that also runs the callbacks. */
internal interface Signalling {
    interface Listener {
        /** This phone just joined or rejoined, so it must connect to the riders in [riders]. */
        fun onWelcome(riders: List<RosterEntry>)
        fun onRoster(riders: List<RosterEntry>)
        fun onPeerMessage(message: Message.Peer)
        fun onRefused(reason: Message.Refused.Reason)
        fun onEnded()
    }

    fun send(message: Message.Peer)

    /** Tells the other side that this rider leaves, and closes. */
    fun leave()

    /** Closes without a goodbye, for example after the Wi-Fi link is lost. */
    fun close()
}

/** The host's side. It keeps the rider list and forwards messages between members. */
internal class SignalHost(
    private val self: RosterEntry,
    private val address: InetAddress,
    port: Int,
    private val executor: Executor,
    private val listener: Signalling.Listener,
) : Signalling {
    private val server = ServerSocket().apply {
        reuseAddress = true
        try {
            bind(InetSocketAddress(address, port))
        } catch (error: IOException) {
            close()
            throw error
        }
    }
    val port: Int get() = server.localPort

    private val connections = LinkedHashSet<SignalConnection>()
    private val riderByConnection = HashMap<SignalConnection, String>()
    private val roster = LinkedHashMap<String, RosterEntry>().apply { put(self.id, self) }
    /** One relay for each pair of members, by their two IDs. */
    private val relays = HashMap<Set<String>, PacketRelay>()
    private var closed = false

    fun start() {
        thread(name = "RideSignalAccept", isDaemon = true) {
            while (!server.isClosed) {
                try {
                    val socket = server.accept()
                    executor.execute { accepted(socket) }
                } catch (_: IOException) {
                    // One bad connection must not stop the server. close() ends the loop.
                    Thread.sleep(50)
                }
            }
        }
    }

    override fun send(message: Message.Peer) {
        connectionOf(message.to)?.send(message)
    }

    override fun leave() {
        connections.toList().forEach { it.finish(Message.End) }
        stop()
    }

    override fun close() {
        val open = connections.toList()
        stop()
        open.forEach { it.close() }
    }

    private fun stop() {
        closed = true
        server.close()
        relays.values.forEach { it.close() }
        relays.clear()
    }

    private fun accepted(socket: Socket) {
        if (closed || connections.size >= MAX_CONNECTIONS) {
            socket.close()
            return
        }
        SignalConnection(socket, executor, ::received, ::disconnected).also { connections += it }.start()
    }

    private fun received(connection: SignalConnection, message: Message) {
        if (closed) return
        val sender = riderByConnection[connection]
        when {
            sender == null -> if (message is Message.Hello) hello(connection, message) else connection.close()
            // The sender comes from the connection, so a member cannot speak for another rider.
            message is Message.Peer -> message.copy(from = sender).let {
                if (it.to == self.id) listener.onPeerMessage(it) else forward(it, connection)
            }
            message == Message.Bye -> {
                removeRider(sender)
                riderByConnection.remove(connection)
                connection.close()
                rosterChanged()
            }
            else -> connection.close()
        }
    }

    /** Passes on WebRTC setup, and adds the relay as one more path to each side. */
    private fun forward(message: Message.Peer, from: SignalConnection) {
        val to = connectionOf(message.to) ?: return
        to.send(message)
        val pair = setOf(message.from, message.to)
        val port = when (message.kind) {
            Message.Peer.Kind.CANDIDATE -> return
            Message.Peer.Kind.OFFER -> {
                relays.remove(pair)?.close()
                // The first side is the rider who made the offer.
                val relay = try {
                    PacketRelay(address, from.address, to.address)
                } catch (_: IOException) {
                    return // The direct path can still work.
                }
                relays[pair] = relay
                relay.start()
                relay.secondPort
            }
            Message.Peer.Kind.ANSWER -> relays[pair]?.firstPort ?: return
        }
        val text = PacketRelay.candidate(address, port)
        to.send(message.copy(kind = Message.Peer.Kind.CANDIDATE, text = text, mid = "0", line = 0))
    }

    private fun removeRider(id: String) {
        roster.remove(id)
        relays.keys.filter { id in it }.forEach { relays.remove(it)?.close() }
    }

    private fun hello(connection: SignalConnection, hello: Message.Hello) {
        if (hello.version != Message.VERSION) {
            connection.finish(Message.Refused(Message.Refused.Reason.VERSION))
            return
        }
        if (hello.id == self.id) {
            connection.close()
            return
        }
        // A rejoin can arrive before the old socket times out.
        connectionOf(hello.id)?.let {
            riderByConnection.remove(it)
            it.close()
        }
        if (hello.id !in roster) {
            // A rider who restarted the app has a new ID. Their old entry is offline.
            roster.values.filter { !it.online && it.name == hello.name }.forEach { removeRider(it.id) }
            if (roster.size >= MAX_RIDERS) roster.values.firstOrNull { !it.online }?.let { removeRider(it.id) }
            if (roster.size >= MAX_RIDERS) {
                connection.finish(Message.Refused(Message.Refused.Reason.FULL))
                return
            }
        }
        riderByConnection[connection] = hello.id
        roster[hello.id] = RosterEntry(hello.id, hello.name, isHost = false, online = true)
        rosterChanged()
    }

    private fun disconnected(connection: SignalConnection) {
        connections -= connection
        val rider = riderByConnection.remove(connection) ?: return
        roster[rider]?.let { roster[rider] = it.copy(online = false) }
        if (!closed) rosterChanged()
    }

    private fun rosterChanged() {
        val riders = roster.values.toList()
        riderByConnection.keys.forEach { it.send(Message.Roster(riders)) }
        listener.onRoster(riders)
    }

    private fun connectionOf(rider: String) = riderByConnection.entries.firstOrNull { it.value == rider }?.key

    companion object {
        const val PORT = 47_800
        const val MAX_RIDERS = 5
        private const val MAX_CONNECTIONS = 10
    }
}

/** A member's side. It keeps trying to reach the host until it is closed. */
internal class SignalMember(
    private val hello: Message.Hello,
    private val host: InetAddress,
    private val port: Int,
    private val executor: Executor,
    private val schedule: (delayMs: Long, action: () -> Unit) -> Unit,
    private val listener: Signalling.Listener,
) : Signalling {
    private val delays = RetryDelays()
    private var connection: SignalConnection? = null
    private var welcomed = false
    private var closed = false

    fun start() {
        thread(name = "RideSignalConnect", isDaemon = true) {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                executor.execute { connected(socket) }
            } catch (_: IOException) {
                socket.close()
                executor.execute { retry() }
            }
        }
    }

    override fun send(message: Message.Peer) {
        connection?.send(message)
    }

    override fun leave() {
        closed = true
        connection?.finish(Message.Bye)
    }

    override fun close() {
        closed = true
        connection?.close()
    }

    private fun connected(socket: Socket) {
        if (closed) {
            socket.close()
            return
        }
        welcomed = false
        connection = SignalConnection(socket, executor, { _, message -> received(message) }, { retry() }).also {
            it.start()
            it.send(hello)
        }
    }

    private fun retry() {
        connection = null
        if (!closed) schedule(delays.next()) { if (!closed) start() }
    }

    private fun received(message: Message) {
        if (closed) return
        when (message) {
            is Message.Roster -> {
                delays.reset()
                if (welcomed) {
                    listener.onRoster(message.riders)
                } else {
                    welcomed = true
                    listener.onWelcome(message.riders)
                }
            }
            is Message.Peer -> if (message.to == hello.id) listener.onPeerMessage(message)
            is Message.Refused -> {
                close()
                listener.onRefused(message.reason)
            }
            Message.End -> {
                close()
                listener.onEnded()
            }
            is Message.Hello, Message.Bye, Message.Ping -> connection?.close()
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5_000
    }
}
