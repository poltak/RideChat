package com.ridechat.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.ridechat.voice.AudioRoute
import com.ridechat.voice.AudioState
import com.ridechat.voice.Band
import com.ridechat.voice.RideError
import com.ridechat.voice.RidePhase
import com.ridechat.voice.RideState

private const val MAX_NAME = 32

@Composable
fun StartScreen(
    setup: Setup,
    error: RideError?,
    denied: Boolean,
    hasLog: Boolean,
    onSetup: (Setup) -> Unit,
    onHost: () -> Unit,
    onJoin: () -> Unit,
    onShareLog: () -> Unit,
    onAppSettings: () -> Unit,
    onWifiSettings: () -> Unit,
) = Screen {
    Text(stringResource(R.string.app_name), Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineLarge)
    Text(stringResource(R.string.tagline))

    if (denied || error == RideError.PERMISSION_MISSING) {
        Notice(stringResource(R.string.permission_help), stringResource(R.string.open_settings), onAppSettings)
    } else if (error != null) {
        ErrorNotice(error, onWifiSettings)
    }

    OutlinedTextField(
        value = setup.name,
        onValueChange = { onSetup(setup.copy(name = it.take(MAX_NAME))) },
        label = { Text(stringResource(R.string.name)) },
        supportingText = { Text(stringResource(R.string.name_help)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    RouteChoice(setup.route) { onSetup(setup.copy(route = it)) }
    Choice(
        stringResource(R.string.band),
        listOf(Band.GHZ_5 to stringResource(R.string.band_5), Band.GHZ_2_4 to stringResource(R.string.band_2)),
        setup.band,
        stringResource(if (setup.band == Band.GHZ_5) R.string.band_5_help else R.string.band_2_help) + " " +
            stringResource(R.string.band_join_help),
    ) { onSetup(setup.copy(band = it)) }

    val ready = setup.name.isNotBlank()
    BigButton(stringResource(R.string.host), stringResource(R.string.host_start_help), ready, onHost)
    BigButton(stringResource(R.string.join), stringResource(R.string.join_help), ready, onJoin)

    Row(
        Modifier.fillMaxWidth().toggleable(setup.log, role = Role.Switch) { onSetup(setup.copy(log = it)) },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.log))
            Help(stringResource(R.string.log_help))
        }
        Switch(checked = setup.log, onCheckedChange = null)
    }
    if (hasLog) {
        Column(Modifier.fillMaxWidth()) {
            TextButton(onClick = onShareLog) { Text(stringResource(R.string.share_log)) }
            Help(stringResource(R.string.share_log_help))
        }
    }
}

@Composable
fun RideScreen(
    state: RideState,
    onMuted: (Boolean) -> Unit,
    onRoute: (AudioRoute) -> Unit,
    onLeave: () -> Unit,
    onWifiSettings: () -> Unit,
) = Screen {
    var confirmEnd by rememberSaveable { mutableStateOf(false) }
    val status = when (state.phase) {
        RidePhase.CONNECTING -> if (state.isHost) R.string.starting else R.string.connecting
        RidePhase.RECONNECTING -> if (state.isHost) R.string.starting else R.string.reconnecting
        RidePhase.LEAVING, RidePhase.IDLE -> R.string.leaving
        RidePhase.ACTIVE -> R.string.active
    }
    Text(
        stringResource(status),
        Modifier.semantics {
            heading()
            liveRegion = LiveRegionMode.Polite
        },
        style = MaterialTheme.typography.headlineMedium,
    )
    if (state.phase == RidePhase.ACTIVE) {
        Text(stringResource(R.string.active_help))
        if (state.isHost) Text(stringResource(R.string.host_help))
    }
    state.error?.let { ErrorNotice(it, onWifiSettings) }
    when (state.audio) {
        AudioState.NO_HEADSET -> Notice(stringResource(R.string.no_headset))
        AudioState.IN_CALL -> Notice(stringResource(R.string.in_call))
        AudioState.ACTIVE -> Unit
    }

    val invite = state.invite
    if (invite != null && state.phase == RidePhase.ACTIVE) InviteCode(invite)

    Text(stringResource(R.string.riders), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
    if (state.riders.isEmpty()) Text(stringResource(R.string.no_riders))
    state.riders.forEach { rider ->
        Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, Arrangement.SpaceBetween) {
            Text(if (rider.isHost) stringResource(R.string.rider_host, rider.name) else rider.name, Modifier.weight(1f))
            Text(
                stringResource(if (rider.connected) R.string.rider_connected else R.string.rider_missing),
                color = if (rider.connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }
    }

    RouteChoice(state.route, onRoute)
    BigButton(
        stringResource(if (state.muted) R.string.unmute else R.string.mute),
        stringResource(if (state.muted) R.string.unmute_help else R.string.mute_help),
    ) { onMuted(!state.muted) }
    OutlinedButton(
        onClick = { if (state.isHost) confirmEnd = true else onLeave() },
        enabled = state.phase != RidePhase.LEAVING,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
    ) { Text(stringResource(R.string.leave)) }

    if (confirmEnd) {
        AlertDialog(
            onDismissRequest = { confirmEnd = false },
            title = { Text(stringResource(R.string.end_title)) },
            text = { Text(stringResource(R.string.end_text)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmEnd = false
                    onLeave()
                }) { Text(stringResource(R.string.end_confirm)) }
            },
            dismissButton = { TextButton(onClick = { confirmEnd = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun InviteCode(invite: String) {
    var shown by rememberSaveable { mutableStateOf(true) }
    if (shown) {
        // One pixel per QR module. The image scales up without blur.
        val code = remember(invite) { BarcodeEncoder().encodeBitmap(invite, BarcodeFormat.QR_CODE, 0, 0).asImageBitmap() }
        val paper = if (isSystemInDarkTheme()) Color(0xFF9E9E9E) else Color.White
        Image(
            code,
            contentDescription = stringResource(R.string.qr),
            filterQuality = FilterQuality.None,
            // Scanners need a light edge around the code. In the dark theme, grey avoids glare at night.
            colorFilter = ColorFilter.tint(paper, BlendMode.Multiply),
            modifier = Modifier.background(paper).padding(8.dp).size(240.dp),
        )
        Text(stringResource(R.string.qr_help))
    }
    TextButton(onClick = { shown = !shown }) { Text(stringResource(if (shown) R.string.hide_qr else R.string.show_qr)) }
}

@Composable
private fun ErrorNotice(error: RideError, onWifiSettings: () -> Unit) {
    val text = when (error) {
        RideError.INVALID_INVITE -> R.string.error_invite
        RideError.PERMISSION_MISSING -> R.string.permission_help
        RideError.WIFI_OFF -> R.string.error_wifi
        RideError.GROUP_FAILED -> R.string.error_group
        RideError.RIDE_FULL -> R.string.error_full
        RideError.DIFFERENT_VERSION -> R.string.error_version
        RideError.ENDED_BY_HOST -> R.string.error_ended
        RideError.START_FAILED -> R.string.error_start
    }
    if (error == RideError.WIFI_OFF) {
        Notice(stringResource(text), stringResource(R.string.open_wifi), onWifiSettings)
    } else {
        Notice(stringResource(text))
    }
}

@Composable
private fun Notice(text: String, action: String? = null, onAction: () -> Unit = {}) {
    Card(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(text)
            if (action != null) TextButton(onClick = onAction) { Text(action) }
        }
    }
}

@Composable
private fun RouteChoice(route: AudioRoute, onRoute: (AudioRoute) -> Unit) = Choice(
    stringResource(R.string.audio),
    listOf(AudioRoute.EARBUDS to stringResource(R.string.earbuds), AudioRoute.PHONE to stringResource(R.string.phone)),
    route,
    stringResource(if (route == AudioRoute.EARBUDS) R.string.earbuds_help else R.string.phone_help),
    onRoute,
)

@Composable
private fun <T> Choice(
    label: String,
    options: List<Pair<T, String>>,
    selected: T,
    help: String,
    onSelect: (T) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.labelLarge)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            options.forEachIndexed { index, (value, text) ->
                SegmentedButton(
                    selected = value == selected,
                    onClick = { onSelect(value) },
                    shape = SegmentedButtonDefaults.itemShape(index, options.size),
                ) { Text(text) }
            }
        }
        Help(help)
    }
}

@Composable
private fun Help(text: String) = Text(
    text,
    style = MaterialTheme.typography.bodyMedium,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
private fun BigButton(text: String, help: String, enabled: Boolean = true, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(4.dp)) {
        // Large enough for gloves.
        Button(onClick, Modifier.fillMaxWidth().heightIn(min = 72.dp), enabled) {
            Text(text, style = MaterialTheme.typography.titleLarge)
        }
        Help(help)
    }
}

@Composable
private fun Screen(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        content = content,
    )
}
