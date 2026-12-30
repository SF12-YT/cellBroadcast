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

## Remote transport protocol (receiver side)

The receiver now includes a remote-first HTTPS sync worker:

- WorkManager polls for commands on a network-constrained 15-minute schedule and retries transient failures.
- Pending reports are uploaded before command polling. A report remains in the durable local outbox until the server returns `acknowledged: true` with the exact same `requestId` and `sequence`.
- Commands are fetched from an opaque server cursor and handed to the headless diagnostic service. The cursor is persisted only after the returned commands have been handed off.
- Requests use HTTPS, a bearer token, bounded response/report sizes, finite connection/read timeouts, and no automatic redirects.
- No endpoint or credential is embedded in the APK. The future host-app provisioning flow must place `base_url`, `device_id`, and `bearer_token` in the receiver's private `cellbroadcast_transport` preferences. An absent configuration leaves local collection/outbox operation intact.

### Host API contract

Configure `base_url` as the HTTPS API root (for example, `https://host.example/api`).

- `POST /v1/reports` with `{"deviceId":"...","report":{...}}`. Return JSON containing `{"acknowledged":true,"requestId":"...","sequence":N}` only after the host has durably accepted that exact report.
- `GET /v1/devices/{deviceId}/commands?cursor={opaque}`. Return `{"commands":[{"requestId":"..."}],"nextCursor":"..."}`. `nextCursor` is optional when there is no cursor advancement.

The server must authenticate and authorise each device token, bind tokens to one device, deduplicate report uploads by `(deviceId, requestId, sequence)`, and make command delivery idempotent. The receiver never treats an HTTP success alone as a report acknowledgement.

This is the receiver transport foundation, not a deployed host backend or completed host application. The two phones still need a reachable HTTPS service between them; an offline receiver cannot be remotely awakened over the internet. A backend and host-app provisioning/acknowledgement flow remain integration work.

CellInfo callback delivery does not prove modem-sample freshness. Multiple records do not prove multiple physical tower sites or multilateration. The receiver never fabricates coordinates or confidence values.

## Build

Requires JDK 17, Android SDK 35, Gradle 8.9, and Android Gradle Plugin 8.7.3.

~~~sh
gradle testZeroPermDebugUnitTest testAdbFineLocDebugUnitTest
gradle assembleZeroPermDebug assembleAdbFineLocDebug
~~~

GitHub Actions runs both flavour test and assemble tasks. No APK is claimed as built until CI or a local Android build succeeds.
