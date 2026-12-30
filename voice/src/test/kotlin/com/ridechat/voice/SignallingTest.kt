package com.ridechat.voice

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.BlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Runs the real host and members over local sockets. */
class SignallingTest {
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val loopback: InetAddress = InetAddress.getLoopbackAddress()
    private val hostEvents = Events()
    private val hostId = Message.newId()
    private val host = SignalHost(RosterEntry(hostId, "Host", isHost = true, online = true), loopback, 0, executor, hostEvents)
        .also { it.start() }

    private class Events : Signalling.Listener {
        val queue: BlockingQueue<Any> = LinkedBlockingQueue()
        override fun onWelcome(riders: List<RosterEntry>) { queue += "welcome" to riders }
        override fun onRoster(riders: List<RosterEntry>) { queue += "roster" to riders }
        override fun onPeerMessage(message: Message.Peer) { queue += message }
        override fun onRefused(reason: Message.Refused.Reason) { queue += reason }
        override fun onEnded() { queue += "ended" }

        fun next(): Any = checkNotNull(queue.poll(5, TimeUnit.SECONDS)) { "no event" }

        /** Skips events until a rider list matches. */
        fun riders(kind: String, matches: (List<RosterEntry>) -> Boolean): List<RosterEntry> {
            while (true) {
                val event = next() as? Pair<*, *> ?: continue
                @Suppress("UNCHECKED_CAST")
                val riders = event.second as List<RosterEntry>
                if (event.first == kind && matches(riders)) return riders
            }
        }
    }

    private class Member(val id: String, val events: Events, val signalling: SignalMember)

    private fun join(name: String, id: String = Message.newId(), version: Int = Message.VERSION): Member {
        val events = Events()
        val member = SignalMember(
            Message.Hello(version, id, name), loopback, host.port, executor,
            { delay, action -> executor.schedule(action, delay, TimeUnit.MILLISECONDS) }, events,
        )
        member.start()
        return Member(id, events, member)
    }

    private fun run(action: () -> Unit) = executor.submit(action).get(5, TimeUnit.SECONDS)

    @After fun stop() {
        run { host.close() }
        executor.shutdownNow()
    }

    @Test fun `members see each other and the host forwards with the true sender`() {
        val ann = join("Ann")
        ann.events.riders("welcome") { it.size == 2 }
        val bob = join("Bob")
        assertEquals(listOf("Host", "Ann", "Bob"), bob.events.riders("welcome") { true }.map { it.name })
        ann.events.riders("roster") { it.size == 3 }

        val offer = Message.Peer(Message.Peer.Kind.OFFER, from = hostId, to = bob.id, link = Message.newId(), text = "v=0\r\n")
        run { ann.signalling.send(offer) }
        assertEquals(offer.copy(from = ann.id), bob.events.next())
        val annPath = bob.events.next() as Message.Peer
        run { bob.signalling.send(offer.copy(kind = Message.Peer.Kind.ANSWER, from = bob.id, to = ann.id)) }
        assertEquals(Message.Peer.Kind.ANSWER, (ann.events.next() as Message.Peer).kind)
        val bobPath = ann.events.next() as Message.Peer
        assertEquals(listOf(bob.id, offer.link), listOf(bobPath.from, bobPath.link))
        relayCarriesPackets(toAnn = port(annPath), toBob = port(bobPath))

        run { ann.signalling.send(offer.copy(to = hostId)) }
        hostEvents.riders("roster") { it.size == 3 }
        assertEquals(offer.copy(from = ann.id, to = hostId), hostEvents.next())
    }

    private fun port(path: Message.Peer) = path.text.split(' ')[5].toInt()

    /** Each side learns the other's port from its first packet, as WebRTC's repeated checks do. */
    private fun relayCarriesPackets(toAnn: Int, toBob: Int) = DatagramSocket(0, loopback).use { ann ->
        DatagramSocket(0, loopback).use { bob ->
            fun send(from: DatagramSocket, port: Int, text: String) =
                from.send(DatagramPacket(text.toByteArray(), text.length, loopback, port))
            fun receive(at: DatagramSocket): Pair<String, Int> {
                at.soTimeout = 5_000
                val packet = DatagramPacket(ByteArray(100), 100)
                at.receive(packet)
                return String(packet.data, 0, packet.length) to packet.port
            }
            send(ann, toBob, "first")
            Thread.sleep(100)
            send(bob, toAnn, "from bob")
            assertEquals("from bob" to toBob, receive(ann))
            send(ann, toBob, "from ann")
            assertEquals("from ann" to toAnn, receive(bob))
        }
    }

    @Test fun `a rejoin keeps one entry and a goodbye removes it`() {
        val ann = join("Ann")
        ann.events.riders("welcome") { true }
        run { ann.signalling.close() }
        hostEvents.riders("roster") { riders -> riders.any { it.id == ann.id && !it.online } }

        val again = join("Ann", ann.id)
        assertEquals(2, again.events.riders("welcome") { true }.size)
        run { again.signalling.leave() }
        hostEvents.riders("roster") { it.size == 1 }
    }

    @Test fun `a restarted app replaces its offline entry`() {
        val old = join("Ann")
        old.events.riders("welcome") { true }
        run { old.signalling.close() }
        hostEvents.riders("roster") { riders -> riders.any { !it.online } }
        val new = join("Ann")
        assertEquals(listOf(hostId, new.id), new.events.riders("welcome") { true }.map { it.id })
    }

    @Test fun `the sixth rider and other versions are refused`() {
        repeat(4) { join("Rider $it").events.riders("welcome") { true } }
        assertEquals(Message.Refused.Reason.FULL, join("Late").events.next())
        assertEquals(Message.Refused.Reason.VERSION, join("Old", version = 99).events.next())
    }

    @Test fun `the host ends the ride for everyone`() {
        val ann = join("Ann")
        ann.events.riders("welcome") { true }
        run { host.leave() }
        while (ann.events.next() != "ended") Unit
    }

    @Test fun `bad input closes only that connection`() {
        for (bad in listOf("hello\n", "{\"type\":\"bye\"}\n", "x".repeat(SignalConnection.MAX_LINE + 1))) {
            Socket(loopback, host.port).use { socket ->
                socket.soTimeout = 5_000
                try {
                    socket.getOutputStream().write(bad.toByteArray())
                    assertEquals(-1, socket.getInputStream().read())
                } catch (error: java.net.SocketException) {
                    // The host can also reset the connection.
                    assertTrue(error !is java.net.ConnectException)
                }
            }
        }
        join("Ann").events.riders("welcome") { it.size == 2 }
    }

    @Test fun `messages survive encoding and unknown ones are rejected`() {
        val id = Message.newId()
        for (message in listOf(
            Message.Hello(1, id, "Zoë"),
            Message.Roster(listOf(RosterEntry(id, "Ann", isHost = true, online = false))),
            Message.Refused(Message.Refused.Reason.FULL),
            Message.Peer(Message.Peer.Kind.CANDIDATE, id, id, id, "a\nb", "0", 1),
            Message.Bye, Message.End, Message.Ping,
        )) {
            val line = Message.encode(message)
            assertTrue('\n' !in line)
            assertEquals(message, Message.decode(line))
        }
        for (bad in listOf("", "[]", "{}", "{\"type\":\"x\"}", "{\"type\":\"hello\",\"version\":1,\"id\":\"../x\",\"name\":\"a\"}")) {
            assertNull(bad, Message.decode(bad))
        }
        assertEquals("Rider", Message.cleanName(" \n"))
    }
}
