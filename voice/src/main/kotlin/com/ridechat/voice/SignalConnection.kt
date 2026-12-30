package com.ridechat.voice

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * One signalling socket. It sends a ping when idle and closes when the other side is silent for 15 seconds.
 * Callbacks run on [executor], and [onClosed] runs once.
 */
internal class SignalConnection(
    private val socket: Socket,
    private val executor: Executor,
    private val onMessage: (SignalConnection, Message) -> Unit,
    private val onClosed: (SignalConnection) -> Unit,
) {
    val address: InetAddress = socket.inetAddress
    private val outgoing = LinkedBlockingQueue<Message>(MAX_QUEUED)
    private val closed = AtomicBoolean()
    @Volatile private var finishing = false

    /** This side closed the connection, so it wants no more messages. */
    @Volatile private var ignoring = false

    fun start() {
        thread(name = "RideSignalRead", isDaemon = true) { readLoop() }
        thread(name = "RideSignalWrite", isDaemon = true) { writeLoop() }
    }

    fun send(message: Message) {
        // A full queue means that the other side stopped reading.
        if (!finishing && !outgoing.offer(message)) close()
    }

    /** Sends [message] and then closes. */
    fun finish(message: Message) {
        send(message)
        finishing = true
        outgoing.offer(Message.Ping) // Wakes the writer so that it sees `finishing`.
    }

    fun close() {
        ignoring = true
        shut()
    }

    private fun shut() {
        if (!closed.compareAndSet(false, true)) return
        try {
            socket.close()
        } catch (_: IOException) {
            // It is closed either way.
        }
        outgoing.clear()
        outgoing.offer(Message.Ping) // Wakes the writer so that its thread ends.
        executor.execute { onClosed(this) }
    }

    private fun readLoop() {
        try {
            socket.soTimeout = SILENCE_MS
            val input = BufferedInputStream(socket.getInputStream())
            while (!closed.get()) {
                val message = Message.decode(readLine(input) ?: break) ?: break
                // A goodbye can be followed at once by the end of the stream, and must still arrive.
                if (message != Message.Ping) executor.execute { if (!ignoring) onMessage(this, message) }
            }
        } catch (_: IOException) {
            // Closed, silent for too long, or a line over the limit.
        }
        shut()
    }

    private fun writeLoop() {
        try {
            socket.tcpNoDelay = true
            val output = socket.getOutputStream()
            while (!closed.get()) {
                val message = outgoing.poll(PING_MS, TimeUnit.MILLISECONDS) ?: Message.Ping
                if (closed.get()) return
                output.write((Message.encode(message) + "\n").toByteArray())
                output.flush()
                if (finishing && outgoing.isEmpty()) break
            }
        } catch (_: IOException) {
            // The other side is gone.
        }
        shut()
    }

    private fun readLine(input: InputStream): String? {
        val line = ByteArrayOutputStream()
        while (true) {
            when (val byte = input.read()) {
                -1 -> return null
                '\n'.code -> return line.toString(Charsets.UTF_8.name())
                else -> {
                    if (line.size() >= MAX_LINE) throw IOException("line too long")
                    line.write(byte)
                }
            }
        }
    }

    companion object {
        const val MAX_LINE = 64 * 1024
        private const val MAX_QUEUED = 256
        private const val PING_MS = 5_000L
        private const val SILENCE_MS = 15_000
    }
}
