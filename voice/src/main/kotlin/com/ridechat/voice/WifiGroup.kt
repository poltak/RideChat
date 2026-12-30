package com.ridechat.voice

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Keeps one Wi-Fi Direct group up until [close]. The host creates it and members join it by name and passphrase.
 * After a drop, both keep trying. [band] is null for a member. All calls and callbacks use the main thread.
 */
@SuppressLint("MissingPermission") // RideVoice checks the permissions before it starts a ride.
internal class WifiGroup(
    private val context: Context,
    private val invite: Invite,
    private val band: Band?,
    private val listener: Listener,
) {
    data class Link(val local: Inet4Address, val host: Inet4Address, val frequencyMhz: Int)

    interface Listener {
        fun onGroupUp(link: Link)
        fun onGroupDown()
        fun onWifiEnabled(enabled: Boolean)
        /** The host could not create its first group. */
        fun onHostFailed()
    }

    private val handler = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(WifiP2pManager::class.java)
    private var channel = openChannel()
    private val delays = RetryDelays()
    private var link: Link? = null
    private var everUp = false
    private var failures = 0
    private var closed = false
    private var enabled = true

    private val attempt = Runnable { attempt() }
    private val attemptTimeout = Runnable { attemptFailed("timeout") }
    private val refresh = Runnable { refresh() }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> setEnabled(
                    intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, 0) == WifiP2pManager.WIFI_P2P_STATE_ENABLED,
                )
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> refresh()
            }
        }
    }

    fun start() {
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        // A group from an earlier run or another app would block this one.
        manager.removeGroup(channel, action { _ -> if (!closed) handler.post(attempt) })
    }

    fun close() {
        if (closed) return
        closed = true
        handler.removeCallbacksAndMessages(null)
        context.unregisterReceiver(receiver)
        val old = channel
        manager.cancelConnect(old, action { manager.removeGroup(old, action { old.close() }) })
    }

    private fun openChannel(): WifiP2pManager.Channel =
        manager.initialize(context, Looper.getMainLooper()) {
            handler.post {
                if (closed) return@post
                channel = openChannel()
                down()
            }
        }

    private fun setEnabled(value: Boolean) {
        if (closed || value == enabled) return
        enabled = value
        listener.onWifiEnabled(value)
        if (value) {
            delays.reset()
            scheduleAttempt()
        } else {
            handler.removeCallbacks(attempt)
            handler.removeCallbacks(attemptTimeout)
            down()
        }
    }

    private fun attempt() {
        if (closed || !enabled || link != null) return
        val config = WifiP2pConfig.Builder()
            .setNetworkName(invite.networkName)
            .setPassphrase(invite.passphrase)
            .setGroupOperatingBand(
                when (band) {
                    null -> WifiP2pConfig.GROUP_OWNER_BAND_AUTO
                    Band.GHZ_2_4 -> WifiP2pConfig.GROUP_OWNER_BAND_2GHZ
                    Band.GHZ_5 -> WifiP2pConfig.GROUP_OWNER_BAND_5GHZ
                },
            )
            .build()
        handler.postDelayed(attemptTimeout, ATTEMPT_TIMEOUT_MS)
        val result = action { reason -> if (reason != null) attemptFailed("reason $reason") }
        if (band != null) manager.createGroup(channel, config, result) else manager.connect(channel, config, result)
    }

    private fun attemptFailed(why: String) {
        if (closed || link != null) return
        Log.i(TAG, "Wi-Fi Direct attempt failed: $why")
        failures++
        if (band != null && !everUp && failures >= HOST_ATTEMPTS) {
            listener.onHostFailed()
            return
        }
        // Android refuses a new attempt while an old one is still open.
        val cleaned = action { scheduleAttempt() }
        if (band != null) manager.removeGroup(channel, cleaned) else manager.cancelConnect(channel, cleaned)
    }

    private fun scheduleAttempt() {
        handler.removeCallbacks(attemptTimeout)
        handler.removeCallbacks(attempt)
        if (!closed && enabled && link == null) handler.postDelayed(attempt, delays.next())
    }

    private fun refresh() {
        if (closed) return
        manager.requestConnectionInfo(channel) { info ->
            manager.requestGroupInfo(channel) { group -> if (!closed) update(info, group) }
        }
    }

    private fun update(info: WifiP2pInfo?, group: WifiP2pGroup?) {
        val host = info?.groupOwnerAddress as? Inet4Address
        if (info?.groupFormed != true || group?.networkName != invite.networkName) {
            down()
            return
        }
        val local = localAddress(group)
        if (host == null || local == null) {
            // The address arrives a moment after the group forms.
            handler.removeCallbacks(refresh)
            handler.postDelayed(refresh, ADDRESS_POLL_MS)
            return
        }
        val next = Link(local, host, group.frequency)
        if (next.local == link?.local && next.host == link?.host) return
        handler.removeCallbacks(attempt)
        handler.removeCallbacks(attemptTimeout)
        delays.reset()
        failures = 0
        everUp = true
        link = next
        listener.onGroupUp(next)
    }

    private fun down() {
        if (link == null) return
        link = null
        listener.onGroupDown()
        scheduleAttempt()
    }

    private fun localAddress(group: WifiP2pGroup): Inet4Address? = try {
        NetworkInterface.getByName(group.`interface`)?.inetAddresses?.asSequence()
            ?.filterIsInstance<Inet4Address>()?.firstOrNull()
    } catch (_: java.net.SocketException) {
        null // The interface went away.
    }

    /** [done] gets null on success or the failure reason. */
    private fun action(done: (Int?) -> Unit) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() = done(null)
        override fun onFailure(reason: Int) = done(reason)
    }

    private companion object {
        const val TAG = "RideWifi"
        const val HOST_ATTEMPTS = 3
        const val ATTEMPT_TIMEOUT_MS = 20_000L
        const val ADDRESS_POLL_MS = 300L
    }
}
