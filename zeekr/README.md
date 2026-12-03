# Zeekr BLE — scan-only build (Android 12+)

This standalone module is part of the Gadgetbridge repository and follows its AGPL-3.0 license.
It replaces the full Gadgetbridge application for the Zeekr detection use case. It does not
depend on `:app`, merge its manifest, initialize `GBApplication`, or include wearable libraries.
The original `app/.../service/btle/BLEScanService.java` remains available to the full application.

Build: `./gradlew :zeekr:assembleDebug :zeekr:testDebugUnitTest`

APK: `zeekr/build/outputs/apk/debug/zeekr-debug.apk`

Application ID: `nodomain.freeyourgadget.gadgetbridge.zeekr` (separate from the full Gadgetbridge).

## Permissions in the final APK

| Permission | Required for |
| --- | --- |
| `android.permission.BLUETOOTH_SCAN` | Scan advertisements. `neverForLocation` avoids location permission; no physical location is calculated. |
| `android.permission.BLUETOOTH_CONNECT` | Query `BluetoothAdapter.isEnabled()` to recover from Bluetooth OFF/ON. No GATT or pairing/connection APIs are used. |
| `android.permission.FOREGROUND_SERVICE` | Keep the scan service running when the activity is closed. |
| `android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE` | Android 14+ permission for the Bluetooth foreground service type. |
| `android.permission.RECEIVE_BOOT_COMPLETED` | Restore the foreground scan service after Android boots. |

Only SCAN and CONNECT are requested at runtime, together as Nearby devices. There is no
Gadgetbridge permission overview, startup permission helper, notification listener, or
"request all permissions" screen. There is no location, background location, Internet,
POST_NOTIFICATIONS, contacts, SMS, call, calendar, DND, overlay, storage/media, fitness,
camera, microphone, exact-alarm, companion-device or wake-lock permission.

The foreground notification is mandatory, but Android 13+ does not require POST_NOTIFICATIONS
to start an FGS. Without that permission its entry is shown in Android's active-app/task-manager
UI instead of the notification drawer. The application does not request that optional permission.

## Operation

Open Zeekr BLE and grant Nearby devices. Scanning starts automatically. The activity can then
be removed from Recents: the service has `stopWithTask=false` and returns `START_STICKY`.
The activity shows service status and offers only a diagnostic-journal export button. It never
stops the service and has no scan/Bluetooth controls. The obsolete manual enabled/disabled setting
is ignored.

With Bluetooth OFF, the foreground service waits for its dynamic Bluetooth receiver, with no
scan registrations, diagnostics or pending restart/health-check timers. Bluetooth ON restores
the main scan and watchdog without opening the activity. START_STICKY recreation checks the
current adapter state and follows the same automatic behavior. Reopening the UI after granting
Nearby devices in Android Settings also ensures the service is started.

Open the app once and grant Nearby devices. After reboot and the first unlock, Android's
`BOOT_COMPLETED` starts the service without opening the activity. If Bluetooth is off, the
service stays in the foreground and waits for Bluetooth ON. `MY_PACKAGE_REPLACED` restores the
service after a compatible in-place update. Both paths skip startup when either BLE permission
is missing. No direct-boot or vendor-specific APIs are used. A force-stopped app must be opened
again to restore normal operation.

To verify on the phone, reboot once with Bluetooth ON and once with Bluetooth OFF. Unlock the
phone without opening Zeekr BLE and check `adb logcat -s ZeekrBLE` for BootReceiver and scan/wait
messages. In the OFF case, turn Bluetooth on and check that the scan starts. Toggle Bluetooth
again while the service is running, then install a newer APK signed by the same key over the
previous version and check for `MY_PACKAGE_REPLACED` and resumed scanning.

The only scan filter is advertised Complete/Short Local Name `Zeekr862`. The cached device name
and a fixed MAC are never used. Every matching result sends the public action
`nodomain.freeyourgadget.gadgetbridge.ZEEKR_NEAR` with `EXTRA_DEVICE_NAME`,
`EXTRA_DEVICE_ADDRESS` (current address), and integer `EXTRA_RSSI`. There is no debounce.

The main filtered scan is registered through the PendingIntent overload of BluetoothLeScanner.
Its explicit, mutable, stable PendingIntent targets a non-exported ScanResultReceiver. Android can
deliver matching results even when the process has to be created again; that receiver sends
ZEEKR_NEAR directly, without opening UI or trying a restricted background FGS launch. A system
ScanFilter is always supplied; the receiver's name check is only an additional guard.

Health checks log registration/power state every 30 seconds while the CPU is running. The
five-second unfiltered diagnostic is now allowed only while interactive, outside Doze and power
saver. It uses its own stable callback and does not replace the main scan. The first result per
check sends BLE_SCANNER_ALIVE with address/RSSI/optional name. Foreign devices are not persisted
or displayed. Screen-off cancels a diagnostic, never the main filtered registration.

Silence is not a failure signal. Since 1.6 the service experimentally refreshes the main
registration four minutes after the last successful registration, even with no packets and
with the screen off. The delay uses elapsedRealtime. After deep sleep, the next available
timer, watchdog, power event, activity resume, or matching packet can trigger one overdue
refresh. A new success starts a fresh four-minute interval. The service reserves a start
budget slot before stopping the active scan. Planned refreshes do not send ZEEKR_NEAR or
BLE_SCANNER_RESTART. Explicit synchronous start errors and asynchronous PendingIntent errors
request recovery after five seconds, with a 60-second recovery cooldown and exponential backoff
capped at five minutes. Error 6 (too frequent scanning) blocks both registrations for five minutes.
The main and diagnostic paths share a persistent start budget: at most four registrations per
35 seconds, across process recreation, reset per boot. This is a conservative application policy,
not a promise about any particular ColorOS firmware quota. Diagnostic errors do not tear down
the main scan. Bluetooth OFF stops both registrations/timers; ON restores scanning automatically.

Error recovery sends `nodomain.freeyourgadget.gadgetbridge.BLE_SCANNER_RESTART` with:
- `EXTRA_RESTART_REASON`: `scan_failed` for explicit error recovery.
- `EXTRA_TIMESTAMP`: Unix timestamp in milliseconds (long).
- `EXTRA_ERROR_CODE`: Android scan error code (int), only when available.

Android suppresses unfiltered scanning with the screen off. The filtered main scan remains active
throughout diagnostics. No extra permissions, location, WakeLock or alarms are added. Handler
checks can be delayed in deep sleep; a foreground service does not keep the CPU awake.
PendingIntent improves process-independent delivery but cannot override ColorOS policies, a
force-stop, radio/firmware failures or platform scanning limits. Real phone/vehicle testing
remains necessary. The current build targets API 34 and runs on Android 12+. Unit tests use
Robolectric API 34.

Service destruction cancels every runnable, stops both scan registrations and unregisters both
runtime receivers. Abrupt process kills may omit onDestroy; the PendingIntent is not tied to a
Java callback. LOW_LATENCY, ALL_MATCHES and zero report delay are requested; actual mode,
controller offload and delivery cadence remain controlled by Android/the Bluetooth controller.

`neverForLocation` can filter some BLE beacons on Android. Check Zeekr advertisements on the
target phone; the app does not add location permissions as an unrequested fallback.

## Verification and CI

`verify-apk.py <aapt> <apk>` inspects the packaged APK, requiring exactly the five permissions
above, one Activity, one Service, BootReceiver and ScanResultReceiver (both non-exported), with no providers. It rejects
Gadgetbridge startup/permission/wearable components. CI runs this audit after the unit tests.

The workflow `.github/workflows/build-zeekr-apk.yml` supports `workflow_dispatch` and pushes
to the module. Artifact `zeekr-ble-minimal-apk` contains `zeekr-debug.apk` and `permissions.txt`.
This is a debug-signed APK; a fresh CI runner can generate a different signing key per run.

Android references:
- https://developer.android.com/develop/connectivity/bluetooth/bt-permissions
- https://developer.android.com/develop/ui/views/notifications/notification-permission
- https://developer.android.com/develop/background-work/services/fgs/service-types#connected-device
- https://developer.android.com/reference/android/bluetooth/le/BluetoothLeScanner

## Exporting diagnostics

Tap **Экспорт диагностического журнала** and choose a text-file destination in the system
document picker. No storage permission or exported file provider is needed. The app keeps two
rotating private files, up to 512 KiB each. Exports include UTC/monotonic timestamps, PID, service
start/stop/task removal, previous process exit, Bluetooth events, scan registration return/error
codes, diagnostic start/end, received Zeekr packets/current MAC/RSSI, sent broadcasts, screen,
Doze, power saver, battery-optimization exemption, firmware build, and actual check intervals.
Planned refresh records include the previous session age, deadline lateness, registration
result, and elapsed time from the stop request to acceptance of the new registration.
Each attributable packet includes its session age. The first new packet after a refresh is
marked `firstAfterRefresh=true`, with its delivery time in the same record.
The retention window depends on packet volume. No other devices' MAC/name data is written to
the persistent journal. Exporting is manual; there is no upload or Internet permission.

See [AUDIT.md](AUDIT.md) for findings, sources and an Android 16 / ColorOS reproduction protocol.
