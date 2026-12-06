# Vela Connect (fork of Vela Maps)

This branch adds one feature to [Vela Maps](https://github.com/PimpinPumpkin/Vela): a paired
iPhone sends a destination over Bluetooth LE, and Vela starts turn-by-turn navigation to it with
its own routing engine. Nothing else in Vela changes. No server, account, Google Play services,
Firebase or MicroG is involved. License: GPL-3.0, as upstream.

The iPhone app and the protocol live beside this repository (`../ios`, `../protocol`). The wire
format is `../protocol/PROTOCOL.md`; `app/src/test/resources/velaconnect/test-vectors.json` is a
copy of `../protocol/test-vectors.json`.

## Branches

| Branch | Base | Use |
|---|---|---|
| `vela-connect` | upstream stable tag `v0.5.2621` | the build that ships (`Vela Connect` APK) |
| `vela-connect-main` | upstream `main` (after nightly v0.5.3180) | the same change kept current with upstream, for the next stable |

## What was added (all new files)

`app/src/main/java/app/vela/connect/`

| File | Role |
|---|---|
| `proto/Crypto.kt` | P-256 ECDH, HKDF-SHA256, HMAC-SHA256, AES-256-GCM (platform JCA) |
| `proto/Messages.kt` | message and inner-message codecs, SECURE framing |
| `proto/Frames.kt` | BLE fragmentation and reassembly |
| `proto/CarEngine.kt` | the car side of pairing and sessions; no Android types, JVM-tested |
| `ConnectStore.kt` | the paired phone; its key encrypted by an Android Keystore key; user prefs |
| `ConnectLog.kt` | exportable diagnostics with no keys, coordinates or place names |
| `ConnectBle.kt` | GATT server + advertiser, one phone link, notification queue |
| `ConnectRuntime.kt` | process holder, the connectedDevice foreground service, boot receiver |
| `ConnectNavigator.kt` | hands a destination to the map; brings Vela forward or posts a notification |
| `ConnectSettingsScreen.kt` | Settings > Vela Connect |
| `DebugInject.kt` | debug builds only: inject a destination with `adb` for emulator tests |

Build: `.github/workflows/vela-connect.yml` (tests and the APK on GitHub Actions; never publishes).

Tests: `app/src/test/java/app/vela/connect/proto/ProtocolTest.kt` (vectors and security rules)
and `InteropCar.kt` (stdin/stdout harness the iOS tests drive).

## Every upstream file changed, and why

| File | Change | Why |
|---|---|---|
| `app/build.gradle.kts` | default `applicationId` `app.vela.connect`; `io.nayuki:qrcodegen:1.8.0` | installs beside the original Vela; draws the pairing QR (MIT, pure Java) |
| `app/src/main/AndroidManifest.xml` | `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT` (stable 0.5.2621 does not declare it), `BLUETOOTH` and `BLUETOOTH_ADMIN` (<=30), `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `RECEIVE_BOOT_COMPLETED`, `SYSTEM_ALERT_WINDOW`, optional `bluetooth_le` feature; `ConnectService`, `ConnectBootReceiver` | the BLE receiver, its service, restart after boot, coming to the front |
| `app/src/main/java/app/vela/VelaApp.kt` | one line: `ConnectRuntime.init(this)` | restarts the receiver at app start when it is on |
| `app/src/main/java/app/vela/ui/map/MapViewModel.kt` | one block at the end of the class (`// ---- Vela Connect (fork)`) and four constants at the end of the file | claims a destination, routes with Vela's own directions-link path, auto-start, replaces a drive only after a route to the new place is found, reports the real outcome |
| `app/src/main/java/app/vela/ui/settings/SettingsRoutes.kt` | `CONNECT` section | the settings page |
| `app/src/main/java/app/vela/ui/settings/SettingsScreen.kt` | one route line | the settings page |
| `app/src/main/java/app/vela/ui/settings/SettingsHub.kt` | one hub row | the settings page is findable |
| `app/src/main/java/app/vela/update/SelfUpdater.kt` | return no update when the package is not `app.vela` | upstream APKs are another app under another key; never offer them here |
| `app/src/main/res/values/strings.xml` | `app_name` = `Vela Connect` | tells the two apps apart on the car |

`MapScreen` is not touched (it sits at the JVM and ART method-size limits).

### Package-dependent pieces checked after the ID change

The FileProvider authority and the satellite meta-data use `${applicationId}`; no code or
resource names the package literally (grep for `"app.vela"`, `targetPackage`, `authorities=`).
Android Auto and the launcher aliases are untouched. Backups are an include list, so the pairing
file is never backed up; `SettingsBackup` lists its files by name and does not see it either.

## How a destination reaches navigation

1. `ConnectBle` reassembles, `CarEngine` authenticates and checks it (range, not 0,0, at most 30
   minutes old, not a duplicate) and answers RECEIVED and VALIDATED.
2. `ConnectNavigator.deliver` stores it in a process-local `StateFlow` (no intent extras, so no
   other app can start a drive) and brings `MainActivity` forward when Vela is not on screen:
   allowed with "Display over other apps" (Android 10+ background start rule). Without it, or if
   the map has not taken it within 8 s, a notification asks for a tap and the phone hears
   NEEDS_TAP.
3. `MapViewModel` claims it, waits up to 15 s for a GPS fix, and, when a drive is running, asks
   the data source for a route first and keeps the drive if there is none. It then opens a
   directions link (`MapLink(directions = true, mode = DRIVE)`) with `autoStartOnRoute` armed,
   the same path as Vela's own "links start navigation" choice, so the route preference, the
   recommended route and the Start gates are Vela's.
4. It reports NAV_STARTED only when `state.navigating` is true and the route's destination is
   within 60 m of the sent point; ROUTE_FAILED with Vela's status text when routing ends with no
   route; SHOWN when auto-navigation is off.

## Build

```bash
# once: JDK 17, Android SDK, and the vendored binaries (docs/BUILDING.md)
./gradlew :app:testDebugUnitTest --tests 'app.vela.connect.*'
VELA_KEYSTORE_PATH=~/.vela-connect-signing/vela-connect.jks VELA_KEY_ALIAS=velaconnect \
VELA_KEYSTORE_PASSWORD="$(cat ~/.vela-connect-signing/password.txt)" \
  ./gradlew :app:assembleRelease -PappVersionCode=<code> -PappVersionName=<name>
```

Signing: one keystore, `~/.vela-connect-signing/vela-connect.jks` (alias `velaconnect`), never
committed. Every APK signed with it updates the previous one in place. Losing it means the next
APK needs an uninstall first, which deletes Vela Connect's saved places and the pairing: back the
folder up.

Version codes: `<upstream run><nn>`, for example `262101` for the first Vela Connect build on
upstream 0.5.2621. A build on a newer upstream always has a higher code.

## Taking a new upstream release

```bash
git fetch upstream --tags
git checkout -b vela-connect-next <new upstream tag>
git cherry-pick <the Vela Connect commits from vela-connect>
```

The conflicts seen so far were list edits (a manifest receiver, the settings enum). After a merge:
run the connect tests, the app unit tests, build debug and release, install the release build and
check logcat for `VerifyError` (upstream rule), and run the emulator check below.

## Emulator check of the navigation hand-off (debug build)

```bash
adb shell am broadcast -a app.vela.connect.DEBUG_DESTINATION --ed lat 38.5449 --ed lng -121.7405 --es name "Davis test"
adb logcat -s VelaConnectTest VelaConnect
```
