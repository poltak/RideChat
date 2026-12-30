# RideChat

RideChat is an Android app that lets 2 to 5 riders talk through their earbuds with no internet, on bicycles or motorbikes. One phone hosts a Wi-Fi Direct group, the others join by QR code, and WebRTC carries the voice.

It needs Android 13 or later. The [plan](docs/plan.md) describes the design and the field test.

## Install

Open this link on each phone, download the APK and open it:

**[Download the latest RideChat.apk](https://github.com/poltak/RideChat/releases/latest/download/RideChat.apk)**

Android asks for permission to install apps from your browser. Everyone in a ride should use the same version. Later versions install over this one.

If Android refuses the install, uninstall the RideChat that is already on the phone first. That happens once, when you change from a build made on a computer to a downloaded release.

## Use

1. Everyone turns on Wi-Fi and connects their earbuds. Nobody needs to join a Wi-Fi network.
2. One rider selects **Host a ride**. The others select **Scan a code to join** and scan the host's screen.
3. Lock the phones and ride. The host should ride near the middle of the group.

A rider who goes out of range rejoins without touching the phone. Two tones mark the loss and the return. The notification has **Mute** and **Leave**. When the host leaves, the ride ends for everyone.

## Options

| Option | What it does | What to pick |
| --- | --- | --- |
| Talk through: Earbuds | Uses the microphone and speakers in your earbuds or headset | Pick this for riding |
| Talk through: Phone speaker | Uses the phone's own microphone and loudspeaker | Pick this to try the app without earbuds |
| Wi-Fi band: 5 GHz | Clearer, because Bluetooth earbuds do not use it. The signal fades sooner and bodies block it more | Start with this |
| Wi-Fi band: 2.4 GHz | Usually reaches a bit further and gets past bodies better, but shares its channels with Bluetooth earbuds | Try this if riders drop out as they spread apart, or if a ride does not start |
| Record a ride log | Saves your location and the voice quality every second, in a file on your phone | Leave it off, unless you want to test range |

Only the host's Wi-Fi band counts. Riders who join use the host's choice.

## Build

You need JDK 17 or later and the Android SDK with platform 36. On a Mac, `brew install openjdk@21` and Android Studio provide them. Run these from the project folder:

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@21
export ANDROID_HOME=~/Library/Android/sdk
./gradlew :app:assembleDebug
```

The app is then at `app/build/outputs/apk/debug/app-debug.apk`.

To install it, turn on USB debugging on the phone, connect the cable and run:

```sh
$ANDROID_HOME/platform-tools/adb install -r app/build/outputs/apk/debug/app-debug.apk
```

You can also send the APK file to a phone and open it there. Android asks for permission to install apps from that source.

## Release

Each push to `main` runs the tests and publishes a signed APK as a new [release](https://github.com/poltak/RideChat/releases). The [release workflow](.github/workflows/release.yml) does this, and nothing else is needed.

It signs with the key in the repository secrets `RIDECHAT_KEYSTORE_BASE64` and `RIDECHAT_KEYSTORE_PASSWORD`. Keep a backup of that key. Without it, a new version cannot install over an old one.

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

## Licenses

The [license texts](app/src/main/assets/licenses) of the libraries are also inside the APK.
