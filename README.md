# RideChat

RideChat is an Android app that lets 2 to 5 riders talk through their earbuds with no internet, on bicycles or motorbikes. One phone hosts a Wi-Fi Direct group, the others join by QR code, and WebRTC carries the voice.

It needs Android 13 or later. The [plan](docs/plan.md) describes the design and the field test.

## Use

1. Everyone turns on Wi-Fi and connects their earbuds. Nobody needs to join a Wi-Fi network.
2. One rider selects **Host a ride**. The others select **Scan a code to join** and scan the host's screen.
3. Lock the phones and ride. The host should ride near the middle of the group.

A rider who goes out of range rejoins without touching the phone. Two tones mark the loss and the return. The notification has **Mute** and **Leave**. When the host leaves, the ride ends for everyone.

## Build

Use JDK 17 or later and Android SDK 36.

```sh
./gradlew :app:assembleDebug
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`.

## Test

```sh
./gradlew :voice:testDebugUnitTest lintDebug
python3 scripts/ride-log-test.py
```

Recent Android emulators support Wi-Fi Direct with each other, so two or three of them can hold a ride on one computer. They support only 2.4 GHz.

## Compare range

Two riders turn on **Record a ride log** before the ride and share their files afterwards. This prints loss and delay by distance:

```sh
python3 scripts/ride-log.py first.csv second.csv
```

## Code

- `voice/` is a library with everything a ride needs except screens. Start with `RideVoice.kt`, which is its whole public API. Another app, such as my-own-maps, can include this module.
- `app/` has the screens and the QR code.
