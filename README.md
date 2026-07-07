# RawTracker

A minimal, distraction-free GPS run tracker for Android. Big numbers, hardware-button controls, heart-rate strap support, and one-tap upload to Strava — nothing else.

Built for running with the phone in a pocket or armband: the entire run is controlled with the volume keys, the touchscreen locks itself while recording, and the display flips between high-contrast black and white so it's readable in direct sunlight.

## Repository layout

| Directory | Platform |
|---|---|
| [`android/`](android/) | Android app (Kotlin, XML views) — the original implementation |
| [`ios/`](ios/) | iOS app (Swift, SwiftUI) — feature-parity port |

## Features

- **1 Hz GPS recording** with noise gating (accuracy, displacement, and speed filters) so distance doesn't creep while you wait at a traffic light
- **Volume-key controls** — start, pause, lap, and save without looking at the screen
- **Bluetooth LE heart-rate straps** — any standard HR profile device (Polar, Garmin, Wahoo, …), with automatic reconnect
- **Laps** with a full-screen summary flash on each lap press
- **.fit export** — share standard FIT files with heart-rate and GPS track
- **Strava upload** — connect once, then post any run from history with one tap
- **Crash-proof recording** — every GPS fix is journaled to disk as it happens; if Android kills the app mid-run, the run auto-resumes with nothing lost
- Foreground service + wakelock keeps recording with the screen off

## Controls

| State | Volume ↑ tap | Volume ↑ hold | Volume ↓ |
|---|---|---|---|
| Idle | Start run | Start run | — |
| Running | Pause | Pause | Lap |
| Paused | Resume | Hold 5 s → save run | — |

Saving is deliberately two-step (pause, then hold) so a run can't be ended by accident.

## Building

### Android

1. Open `android/` in Android Studio (AGP 9, compileSdk 36, minSdk 26).
2. For Strava upload, create an API application at [strava.com/settings/api](https://www.strava.com/settings/api) with **Authorization Callback Domain** set to `localhost`, then add to `android/local.properties`:

   ```properties
   strava.clientId=YOUR_CLIENT_ID
   strava.clientSecret=YOUR_CLIENT_SECRET
   ```

   The app builds and runs fine without these — the Strava button explains what's missing.
3. Build and install: `cd android && ./gradlew installDebug`

### iOS

1. Requires Xcode 16+ and [XcodeGen](https://github.com/yonaskolb/XcodeGen) (`brew install xcodegen`).
2. Copy `ios/Config/Secrets.template.xcconfig` to `ios/Config/Secrets.xcconfig` and fill in the same Strava credentials.
3. `cd ios && xcodegen generate && open RawTracker.xcodeproj`

> The iOS app uses the volume buttons for run control via an AVAudioSession
> workaround. This is against App Store review guidelines, so the iOS build is
> intended for sideloading, not App Store distribution.

> Note: new Strava API applications are limited to one connected athlete (you). Distributing to other users requires a [capacity increase request](https://developers.strava.com) from Strava.

## Architecture

```
ui/MainActivity          dumb renderer + volume-key handling
ui/HistoryActivity       past runs, .fit sharing, Strava upload
service/RunTrackingService   foreground service — the source of truth (StateFlow<RunState>)
tracking/DistanceCalculator  GPS noise gating + cumulative distance
tracking/RunJournal      write-ahead log for crash recovery
ble/HeartRateManager     BLE heart-rate profile client
strava/StravaManager     OAuth + FIT upload
util/FitFileExporter     Garmin FIT encoding
```

`RunTrackingService` is a started + bound foreground service; the activity binds to observe state and issue commands, and the service outlives the activity for the duration of a run.

## Permissions

Location ("Allow all the time" for screen-off tracking), Bluetooth (heart-rate straps only), notifications (recording status), and a battery-optimization exemption so long runs aren't throttled. The app walks through each of these on first launch and explains why.

## Credits

- Metric numerals set in [Barlow](https://github.com/jpt/barlow) (SIL Open Font License)
- "Connect with Strava" button artwork © Strava, used per the [Strava brand guidelines](https://developers.strava.com/guidelines/)
- FIT encoding via the Garmin FIT SDK
