# RideChat rewrite plan

Date: 30 December 2026. Status: built and tested on emulators. The field test with real phones is next.

RideChat lets 2 to 5 riders on bicycles or motorbikes talk through Bluetooth earbuds with no internet. One phone hosts a Wi-Fi Direct group. The others join it by QR code, and every phone sends voice to every other phone with WebRTC.

This is a rewrite from an empty project. It reuses no code from the first version, which stays in Git history.

## Features

1. Host a ride, with a choice of 2.4 or 5 GHz.
2. Join a ride by scanning the host's QR code.
3. Open-mic group voice for 2 to 5 riders.
4. Bluetooth earbuds, or the phone's own mic and speaker.
5. Voice that continues with the screen locked.
6. Automatic rejoining after a rider goes out of range.
7. A tone when a rider drops out and a different tone when they return.
8. A ride screen with the riders, their connection state, mute and leave.
9. Mute and leave in the notification.
10. A pause during phone calls, then automatic resume.
11. An optional ride log for field tests.

Left out: backup host, voice activation, saved groups, push-to-talk, text chat, music sharing, location sharing, recording and accounts. Internet fallback (`ridechat-dur`) and iPhone support (`ridechat-8q6`) come later.

If the host's phone stops, the ride ends for everyone and somebody must host a new one.

## Structure

The project has two Gradle modules.

| Module | Contents |
| --- | --- |
| `:voice` | An Android library with the Wi-Fi Direct group, signalling, WebRTC, audio routing, foreground service, notification and ride log |
| `:app` | Compose screens, permission requests, and QR display and scanning |

`:voice` has no screens, no Compose and no QR code. It takes and returns the invite as a string. That boundary is all the preparation for my-own-maps that the design needs.

### Moving it to my-own-maps later

my-own-maps is a Capacitor app with Java plugins. It would include `:voice` and add one Capacitor plugin that calls it, next to `GmLiveLocationPlugin`. The web client would draw the screens.

Three choices keep that easy:

- The public API uses plain methods, one listener and immutable state objects. Java can call it without coroutines or `Flow`.
- `:voice` uses the same Android Gradle plugin 8.13.0, Gradle 8.14.3 and SDK 36 as my-own-maps does today.
- `:voice` owns its foreground service, so it can run beside the my-own-maps location service.

my-own-maps supports Android 7 and `:voice` needs Android 13. The port must hide the feature on older phones. The WebRTC library adds about 12 MB of native code for each processor type, before APK compression.

### Public API

```kotlin
object RideVoice {
    val REQUIRED_PERMISSIONS: List<String>
    fun host(context: Context, options: HostOptions)   // name, band, route, logRide
    fun join(context: Context, options: JoinOptions)   // name, invite, route, logRide
    fun setMuted(muted: Boolean)
    fun setAudioRoute(route: AudioRoute)               // EARBUDS or PHONE
    fun leave()
    fun logFiles(context: Context): List<File>
    val state: RideState
    fun addListener(listener: RideListener)
    fun removeListener(listener: RideListener)
}
```

`RideState` holds the phase, invite, riders with their connection state, mute state, audio state and last error. Calls and listener callbacks use the main thread.

## How it works

### Wi-Fi Direct group

- The host creates a group with `WifiP2pManager.createGroup` and a `WifiP2pConfig` that contains a random `DIRECT-xy` name, a random passphrase and the chosen band. The band defaults to 5 GHz because Bluetooth uses 2.4 GHz.
- If the phone cannot create a group on that band, the app shows the error and lets the host choose the other band. It does not switch without telling the host.
- The invite is a versioned string with the network name and passphrase. The app creates new values for each ride.
- A member joins with the same name and passphrase. When the group drops, the member retries after 1, 2 and 4 seconds, then every 5 seconds until the rider leaves.
- The minimum version is Android 13. It allows Wi-Fi Direct through `NEARBY_WIFI_DEVICES`, without location permission.

### Signalling

- The host listens on a TCP socket that is bound to its group address. It is not reachable from other networks.
- Messages are JSON, one per line. The types are `hello`, `roster`, `offer`, `answer`, `candidate`, `bye` and `end`. The host forwards offers, answers and candidates between members.
- The host sets the sender of each forwarded message from the connection it arrived on. It rejects unknown types, lines over 64 KB and a sixth rider.
- The joining rider sends an offer to every rider already in the roster. A rejoining rider does the same with new connections, so there is one code path for both.
- The random passphrase controls who can join. WebRTC encrypts the voice between each pair of phones. Anyone who sees the QR code can join that ride.

### Voice

- Each phone has one `PeerConnection` per other rider, so a five-rider group has 10 connections and each phone has 4.
- `NetworkMonitorAutoDetect.setIncludeWifiDirect(true)` must run before WebRTC starts. It is off by default, and it makes WebRTC report the Wi-Fi Direct interface.
- The host also opens a small UDP relay for each pair of members and offers it as a low-priority path. The Android emulator blocks direct traffic between members, and some phones may do the same. WebRTC uses a direct path when one works. Relayed voice stays encrypted between the two members.
- WebRTC's network monitor starts with the ride. If it starts with the first connection, that connection can miss the Wi-Fi Direct interface.
- There are no STUN or TURN servers. The app drops every candidate outside the group's subnet, so no voice goes over mobile data or a home network.
- WebRTC supplies Opus, the jitter buffer, loss handling, echo cancellation and noise suppression. Keep its defaults until a field test shows a problem.
- A lost signalling socket does not stop voice that still works. WebRTC's own connection state decides when a rider has dropped out.

### Audio

- Use `MODE_IN_COMMUNICATION` and `AudioManager.setCommunicationDevice` to select the earbuds or the phone.
- If the earbuds disconnect, stop sending and show the reason. Resume when they return. Do not move to the phone's speaker unless the rider selects it.
- Pause on a temporary loss of audio focus or a phone call. Resume afterwards with the earlier mute state. A permanent loss, such as a music app starting, does not stop the ride.
- Play the dropout and return tones with `ToneGenerator`, so there are no sound files.

### Locked screen

- A foreground service of type `microphone|connectedDevice` starts while the app is visible and holds a partial wake lock until the ride ends.
- The service adds the `location` type only when the ride log is on.
- A Wi-Fi lock is not useful. Android 14 and later replace the high-performance lock with a low-latency lock, which works only with the screen on. The field test must measure delay with the screen locked.

### Ride log

- The rider turns it on before the ride. It needs location permission, and the rest of the app does not.
- Each phone writes a CSV row for each connected rider once per second with the GPS time, its own position, the band, and the loss, jitter and round-trip time for each rider. The file stays on the phone until the rider shares it.
- `scripts/ride-log.py` combines two files and prints loss and delay by distance. Phones do not send positions to each other.

## Dependencies

| Dependency | Use | License | Notes |
| --- | --- | --- | --- |
| `io.github.webrtc-sdk:android:150.7871.10` | Voice | BSD 3-Clause | Released December 2026. The ARM64 library has 16 KB page alignment. Stream's alternative was last released in September 2025. |
| `com.journeyapps:zxing-android-embedded:4.3.0` | QR display and scanning, in `:app` only | Apache 2.0 | It works offline from the first launch. Its last release was in 2021. Google's scanner is newer but downloads a module before first use. |
| AndroidX Core, Activity Compose, Material 3 | Screens | Apache 2.0 | Standard Android libraries. |

## Build order

All of this ships together before the first field test. The order only follows what each part needs.

1. Remove the old project and create the two modules.
2. Wi-Fi Direct group: host, join and rejoin.
3. Signalling and the rider list.
4. WebRTC voice between all riders.
5. Audio routes, phone calls and tones.
6. Foreground service and notification.
7. App screens, permissions and QR codes.
8. Ride log and its script.
9. Field test.

Unit tests cover the invite format, signalling messages and their limits, the rider list, the rejoin timing, the audio pause rules and the log script. Everything that uses a radio needs real phones.

## Field test

Use at least two phones, then three or more, with mobile data off and no home Wi-Fi.

- Every rider hears every other rider, including two members who are not the host.
- Voice continues for 60 minutes with all screens locked.
- A rider who goes out of range and returns is talking again without touching the phone.
- Earbuds that disconnect and reconnect recover without touching the phone.
- An incoming phone call pauses the ride, and voice resumes afterwards.
- Ride logs show loss and delay by distance on 2.4 and 5 GHz, with phones in pockets.

## Risks to check on real phones

- **Joining prompts.** An Android 16 emulator joins and rejoins with no prompt, also with the screen locked. Phone makers can change this, so check it on each model.
- **Range.** One [vehicle study](https://www.arxiv.org/abs/2501.12317) measured about 75 m between smartphones on 2.4 GHz. Motorbikes often ride further apart than that.
- **Android 13 minimum.** Check it against the group's phones. Android 12 would need location permission and more background rules.
- **Android 17.** Targeting SDK 37 adds a local network permission. The plan targets SDK 36, so this applies only at a later upgrade.
