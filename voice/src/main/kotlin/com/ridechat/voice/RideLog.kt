package com.ridechat.voice

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Writes one CSV row per connected rider each second. The file stays on this phone. */
@SuppressLint("MissingPermission") // RideVoice checks the location permission before it starts a logged ride.
internal class RideLog(context: Context, private val self: RosterEntry) {
    var frequencyMhz = 0

    private val handler = Handler(Looper.getMainLooper())
    private val location = context.getSystemService(LocationManager::class.java)
    private val file = File(directory(context), "ride-${LocalDateTime.now().format(NAME)}-${self.id}.csv")
    private var fix: Location? = null
    private val onLocation = LocationListener { fix = it }
    private lateinit var collect: ((RosterEntry, PeerStats) -> Unit) -> Unit

    private val tick = object : Runnable {
        override fun run() {
            collect(::write)
            handler.postDelayed(this, PERIOD_MS)
        }
    }

    fun start(collect: ((RosterEntry, PeerStats) -> Unit) -> Unit) {
        this.collect = collect
        append(HEADER)
        if (LocationManager.GPS_PROVIDER in location.allProviders) {
            location.requestLocationUpdates(
                LocationManager.GPS_PROVIDER, PERIOD_MS, 0f, onLocation, Looper.getMainLooper(),
            )
        }
        handler.post(tick)
    }

    fun close() {
        handler.removeCallbacksAndMessages(null)
        location.removeUpdates(onLocation)
    }

    private fun write(rider: RosterEntry, stats: PeerStats) {
        // Without a recent position the row has no distance, and phone clocks can differ. Skip it.
        val fix = fix ?: return
        val ageMs = (SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos) / 1_000_000
        if (ageMs > MAX_FIX_AGE_MS) return
        append(
            String.format(
                Locale.ROOT, "%d,%s,%s,%.6f,%.6f,%.0f,%d,%d,%d,%.1f,%.1f",
                fix.time + ageMs, self.id, rider.id, fix.latitude, fix.longitude, fix.accuracy,
                frequencyMhz, stats.received, stats.lost, stats.jitterMs, stats.roundTripMs,
            ),
        )
    }

    private fun append(line: String) {
        try {
            file.appendText(line + "\n")
        } catch (error: IOException) {
            Log.w("RideLog", "Could not write the ride log", error)
        }
    }

    companion object {
        const val HEADER = "gps_time_ms,rider,peer,lat,lon,accuracy_m,frequency_mhz,received,lost,jitter_ms,rtt_ms"
        private const val PERIOD_MS = 1_000L
        private const val MAX_FIX_AGE_MS = 3_000L
        private val NAME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

        private fun directory(context: Context) = File(context.filesDir, "ride-logs").apply { mkdirs() }

        fun files(context: Context): List<File> =
            directory(context).listFiles().orEmpty().sortedByDescending { it.name }
    }
}
