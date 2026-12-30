package com.ridechat.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RulesTest {
    @Test fun `invite survives the QR code and other text does not parse`() {
        val invite = Invite.create()
        assertEquals(invite, Invite.parse(" $invite\n"))
        assertNotEquals(invite, Invite.create())
        assertTrue(invite.passphrase.length in 8..63)
        assertTrue(invite.networkName.toByteArray().size <= 32)
        for (bad in listOf("", "https://example.com", "ridechat:2:${invite.networkName}:${invite.passphrase}", "$invite:x")) {
            assertNull(bad, Invite.parse(bad))
        }
    }

    @Test fun `retry waits grow to five seconds and reset`() {
        val delays = RetryDelays()
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 5_000L, 5_000L), List(5) { delays.next() })
        delays.reset()
        assertEquals(1_000L, delays.next())
    }

    @Test fun `lost earbuds pause voice and never count as the phone`() {
        val ready = AudioRules(AudioRoute.EARBUDS, deviceReady = true)
        assertTrue(ready.send && ready.play)
        val lost = ready.copy(deviceReady = false)
        assertEquals(AudioState.NO_HEADSET, lost.state)
        assertFalse(lost.send || lost.play)
        val phoneStarting = AudioRules(AudioRoute.PHONE)
        assertFalse(phoneStarting.send || phoneStarting.play)
    }

    @Test fun `a phone call pauses both directions and mute survives it`() {
        val muted = AudioRules(AudioRoute.PHONE, deviceReady = true, muted = true)
        assertTrue(muted.play)
        assertFalse(muted.send)
        for (call in listOf(muted.copy(inCall = true), muted.copy(focusLost = true))) {
            assertEquals(AudioState.IN_CALL, call.state)
            assertFalse(call.send || call.play)
        }
        val after = muted.copy(inCall = true).copy(inCall = false)
        assertTrue(after.play)
        assertFalse(after.send)
    }

    @Test fun `only candidates in the ride's network pass`() {
        fun candidate(address: String) = "candidate:1 1 udp 2122260223 $address 50000 typ host generation 0"
        val own = "192.168.49.23"
        assertTrue(VoiceMesh.sameNetwork(own, candidate("192.168.49.1")))
        for (other in listOf("192.168.4.9", "10.0.0.2", "fe80::1", "abc.local")) {
            assertFalse(other, VoiceMesh.sameNetwork(own, candidate(other)))
        }
        assertFalse(VoiceMesh.sameNetwork(own, "candidate:1"))
    }
}
