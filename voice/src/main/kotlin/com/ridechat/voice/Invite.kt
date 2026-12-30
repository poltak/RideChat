package com.ridechat.voice

import java.security.SecureRandom

/** The Wi-Fi Direct login for one ride. Its text form is the content of the QR code. */
internal data class Invite(val networkName: String, val passphrase: String) {
    override fun toString() = "$PREFIX$networkName:$passphrase"

    companion object {
        private const val PREFIX = "ridechat:1:"
        private const val LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
        // Android requires the "DIRECT-xy" start.
        private val FORMAT = Regex("ridechat:1:(DIRECT-[A-Za-z0-9]{2}-ride-[A-Za-z0-9]{4}):([A-Za-z0-9]{20})")

        fun create(random: SecureRandom = SecureRandom()): Invite {
            fun text(length: Int) = String(CharArray(length) { LETTERS[random.nextInt(LETTERS.length)] })
            return Invite("DIRECT-${text(2)}-ride-${text(4)}", text(20))
        }

        /** Returns null when the text is not a RideChat invite of this version. */
        fun parse(text: String): Invite? =
            FORMAT.matchEntire(text.trim())?.destructured?.let { (name, passphrase) -> Invite(name, passphrase) }
    }
}
