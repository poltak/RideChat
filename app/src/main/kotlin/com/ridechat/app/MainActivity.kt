package com.ridechat.app

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import com.journeyapps.barcodescanner.CaptureActivity
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.ridechat.voice.AudioRoute
import com.ridechat.voice.Band
import com.ridechat.voice.HostOptions
import com.ridechat.voice.JoinOptions
import com.ridechat.voice.RideListener
import com.ridechat.voice.RidePhase
import com.ridechat.voice.RideVoice

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val context = LocalContext.current
            val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            MaterialTheme(colorScheme = colors) { Surface { App() } }
        }
    }
}

/** A scanner that follows the phone's orientation. The manifest sets that. */
class ScanActivity : CaptureActivity()

/** What the rider chose on the start screen. The name, audio route and band stay for the next ride. */
data class Setup(val name: String, val route: AudioRoute, val band: Band, val log: Boolean)

@Composable
private fun App() {
    val context = LocalContext.current
    val saved = remember { context.getSharedPreferences("setup", android.content.Context.MODE_PRIVATE) }
    var state by remember { mutableStateOf(RideVoice.state) }
    DisposableEffect(Unit) {
        val listener = RideListener { state = it }
        RideVoice.addListener(listener)
        onDispose { RideVoice.removeListener(listener) }
    }

    var name by rememberSaveable { mutableStateOf(saved.getString("name", "").orEmpty()) }
    var route by rememberSaveable { mutableStateOf(AudioRoute.valueOf(saved.getString("route", null) ?: "EARBUDS")) }
    var band by rememberSaveable { mutableStateOf(Band.valueOf(saved.getString("band", null) ?: "GHZ_5")) }
    var log by rememberSaveable { mutableStateOf(false) }
    var hosting by rememberSaveable { mutableStateOf(false) }
    var denied by rememberSaveable { mutableStateOf(false) }

    val scanPrompt = stringResource(R.string.scan_prompt)
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let { RideVoice.join(context, JoinOptions(name, it, route, log)) }
    }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        val needed = RideVoice.REQUIRED_PERMISSIONS + if (log) listOf(RideVoice.LOG_PERMISSION) else emptyList()
        denied = needed.any { granted[it] != true }
        if (denied) return@rememberLauncherForActivityResult
        if (hosting) {
            RideVoice.host(context, HostOptions(name, band, route, log))
        } else {
            scanner.launch(
                ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setCaptureActivity(ScanActivity::class.java)
                    .setPrompt(scanPrompt).setBeepEnabled(false).setOrientationLocked(false),
            )
        }
    }
    fun begin(host: Boolean) {
        hosting = host
        saved.edit().putString("name", name).putString("route", route.name).putString("band", band.name).apply()
        val wanted = RideVoice.REQUIRED_PERMISSIONS + Manifest.permission.POST_NOTIFICATIONS +
            // Android only offers precise location together with approximate location.
            if (log) listOf(RideVoice.LOG_PERMISSION, Manifest.permission.ACCESS_COARSE_LOCATION) else emptyList()
        permissions.launch(wanted.toTypedArray())
    }

    if (state.phase == RidePhase.IDLE) {
        StartScreen(
            setup = Setup(name, route, band, log),
            error = state.error,
            denied = denied,
            hasLog = remember(state.phase) { RideVoice.logFiles(context).isNotEmpty() },
            onSetup = {
                name = it.name
                route = it.route
                band = it.band
                log = it.log
            },
            onHost = { begin(host = true) },
            onJoin = { begin(host = false) },
            onShareLog = {
                val file = RideVoice.logFiles(context).first()
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
                val share = Intent(Intent.ACTION_SEND).setType("text/csv").putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                context.startActivity(Intent.createChooser(share, null))
            },
            onAppSettings = {
                val app = Uri.fromParts("package", context.packageName, null)
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app))
            },
            onWifiSettings = { context.startActivity(Intent(Settings.Panel.ACTION_WIFI)) },
        )
    } else {
        RideScreen(
            state = state,
            onMuted = RideVoice::setMuted,
            onRoute = {
                route = it
                RideVoice.setAudioRoute(it)
            },
            onLeave = RideVoice::leave,
            onWifiSettings = { context.startActivity(Intent(Settings.Panel.ACTION_WIFI)) },
        )
    }
}
