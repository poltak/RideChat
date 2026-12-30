package com.ridechat.voice

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import kotlin.concurrent.thread

/**
 * Forwards packets between two members through the host, because some phones block direct traffic between the
 * members of their group. Each member has its own port here. The packets stay encrypted between the members.
 */
internal class PacketRelay(address: InetAddress, first: InetAddress, second: InetAddress) {
    private class Side(address: InetAddress, val member: InetAddress) {
        val socket = DatagramSocket(InetSocketAddress(address, 0))
        /** The member's port, known after their first packet. */
        @Volatile var target: SocketAddress? = null
    }

    private val firstSide = Side(address, first)
    private val secondSide = try {
        Side(address, second)
    } catch (error: IOException) {
        firstSide.socket.close()
        throw error
    }

    /** The port that the first member uses to reach the second. */
    val firstPort: Int get() = firstSide.socket.localPort
    val secondPort: Int get() = secondSide.socket.localPort

    fun start() {
        forward(firstSide, secondSide)
        forward(secondSide, firstSide)
    }

    fun close() {
        firstSide.socket.close()
        secondSide.socket.close()
    }

    private fun forward(from: Side, to: Side) = thread(name = "RideRelay", isDaemon = true) {
        val packet = DatagramPacket(ByteArray(MAX_PACKET), MAX_PACKET)
        while (!from.socket.isClosed) {
            try {
                packet.length = MAX_PACKET
                from.socket.receive(packet)
                if (packet.address != from.member) continue
                from.target = packet.socketAddress
                val target = to.target ?: continue
                to.socket.send(DatagramPacket(packet.data, packet.length, target))
            } catch (_: IOException) {
                // A lost packet is normal when a member is out of range. close() ends the loop.
            }
        }
    }

    companion object {
        private const val MAX_PACKET = 2_048

        /** Its low priority makes WebRTC prefer a direct path when one works. */
        fun candidate(host: InetAddress, port: Int) = "candidate:9 1 udp 1000 ${host.hostAddress} $port typ host"
    }
}
