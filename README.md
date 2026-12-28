# cellBroadcast

Headless Android cellular-diagnostics receiver.

- Application ID: com.android.cb
- Application name: cellBroadcast
- Receiver device: no Activity, launcher entry, screens, or in-app UI.
- Host device: a separate UI-equipped app handles requests, report presentation, tower-database lookup, and evidence-based approximate-location estimates.

## Permission flavours

| Variant | Location permission | Behaviour |
|---|---|---|
| zeroPerm | None | Does not call CellInfo APIs; reports cell identity unavailable. |
| adbFineLoc | ACCESS_FINE_LOCATION declared | Never requests permission at runtime; intended for externally granted ADB experiments. |

No coarse-location permission is declared. The app never requests runtime location permission.

## Scope of this initial foundation

This first commit establishes the Android project, permission flavours, headless foreground service, local report/reservation storage, tests, and CI. It is not yet a complete remote transport implementation. Remote-first delivery and store-and-forward require a reachable transport plus host acknowledgement; an offline device cannot be remotely awakened over the internet.

CellInfo callback delivery does not prove modem-sample freshness. Multiple records do not prove multiple physical tower sites or multilateration. The receiver never fabricates coordinates or confidence values.

## Build

Requires JDK 17, Android SDK 35, Gradle 8.9, and Android Gradle Plugin 8.7.3.

~~~sh
gradle testZeroPermDebugUnitTest testAdbFineLocDebugUnitTest
gradle assembleZeroPermDebug assembleAdbFineLocDebug
~~~

GitHub Actions runs both flavour test and assemble tasks. No APK is claimed as built until CI or a local Android build succeeds.
