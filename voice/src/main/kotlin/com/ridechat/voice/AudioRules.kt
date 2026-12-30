package com.ridechat.voice

/** Decides whether voice may flow. It has no Android calls, so unit tests cover it. */
internal data class AudioRules(
    val route: AudioRoute,
    /** The selected device is connected and in use. */
    val deviceReady: Boolean = false,
    /** A phone call rings or runs. */
    val inCall: Boolean = false,
    /** Another app, such as an internet call, took the audio for a short time. */
    val focusLost: Boolean = false,
    val muted: Boolean = false,
) {
    val state: AudioState
        get() = when {
            inCall || focusLost -> AudioState.IN_CALL
            !deviceReady && route == AudioRoute.EARBUDS -> AudioState.NO_HEADSET
            else -> AudioState.ACTIVE
        }

    /** The device check also covers PHONE, so that no sound plays while Android still changes the route. */
    val play: Boolean get() = state == AudioState.ACTIVE && deviceReady
    val send: Boolean get() = play && !muted
}
