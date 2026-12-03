# Zeekr BLE stability audit — 2026-12-02

## Follow-up — 2026-12-03, Zeekr BLE 1.6

The supplied OnePlus 15 trace (CPH2745_17.0.1.201(EX01), SDK 37) shows roughly 7 min 52 s
between Zeekr packets across 13:59:34–14:07:25 Moscow time. At 14:07:24 the service still
reported an active registration in the same process, with Bluetooth on, battery exemption
enabled, and both Doze and power saver false. Packet delivery resumed around the screen-on
event. A fresh registration after Bluetooth OFF/ON delivered a packet with the screen
still off. The trace lacks an independent record of the car's advertisements throughout
the gap and the scanner's actual radio mode.

AOSP ScanManager can downgrade long-running filtered scans in `regularScanTimeout`. It
also has separate screen-off scan settings. The Bluetooth stack's timeout is configurable,
and the app log cannot show whether this policy triggered on the supplied ColorOS build.
Four minutes is an experimental registration interval chosen for this test.
[AOSP ScanManager](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/refs/heads/main/android/app/src/com/android/bluetooth/le_scan/ScanManager.java#1554)
and [AOSP AdapterService](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/refs/heads/main/android/app/src/com/android/bluetooth/btservice/AdapterService.java#6982).

For comparison with 1.5, approach the car a second time without turning on the phone
screen and note the exact time. Export after the trial. Compare `previousAgeMs`,
`overdueMs`, `gapMs`, and the first marked packet with screen events and MacroDroid's log.
`gapMs` measures elapsed time between the app's stop request and acceptance of the new
registration. The controller's actual time off the air is unavailable through these APIs.
If the attempt fails, the log records the attempt duration and the gap through error
recovery separately. Repeating the test on the affected OnePlus is necessary to evaluate
the change.

Scope: standalone `:zeekr`, baseline commit `698cd8c` (1.4), corrected build 1.5.
No phone/vehicle trace was available for the original 1.5 audit below. The findings distinguish observed code defects
from hypotheses about the reported ColorOS behavior.

## Findings and corrections

| Area | Baseline evidence | Change / remaining limit |
| --- | --- | --- |
| Name filter | Main startScan supplied ScanFilter.Builder.setDeviceName("Zeekr862"). MAC was not used. Callback also checked advertised name. | Keep the actual system filter. API filter does not guarantee controller hardware offload of every field. Capability is logged; it is not proof of name offload. |
| Main delivery | A process-bound ScanCallback required the service process to remain alive. | Register an explicit mutable PendingIntent to a private manifest receiver. It broadcasts ZEEKR_NEAR directly even without a live service instance. Same extras, every matching result, no debounce/GATT/MAC identity. |
| Foreground service | connectedDevice type, ongoing channel notification, startForeground, START_STICKY and stopWithTask=false were present. | Preserve them, log promotion failures/previous process exits. FGS is not a permanent CPU wakelock and does not override OEM policies. POST_NOTIFICATIONS remains optional and unrequested. |
| False watchdog timeout | Every 30 s a null-filter diagnostic ran, including screen-off. After 60 s without results, it could restart the main scanner once a minute. | Screen-off unfiltered scanning is suppressed by Android. Silence does not prove a dead session. Remove silence-driven restarts; diagnostics are interactive-only. Log inactivity and missed/delayed health-check intervals instead. |
| Doze/deep sleep | Handler delays were implicitly used as if they were wall-clock deadlines. | Log actual monotonic gaps, screen/Doze/saver changes and optimization exemption. No alarm/wakelock workaround. PendingIntent delivery is independent of Handler scheduling, but not a firmware power-policy bypass. |
| Bluetooth OFF/ON | Dynamic receiver and wait-in-FGS behavior already existed. | Preserve waiting, cancel both registrations/timers on OFF, restore on ON; stable PendingIntent identity stops an orphan registration before replacement. |
| Failures and session lifecycle | Main onScanFailed supported retries, but null diagnostics could create false failures and no durable evidence existed. | Handle both PendingIntent start return values and async error extras. Separate diagnostic failures, exponential recovery backoff, shared cooldown, recorded teardown/exceptions. There is no public Android API proving a silent session is alive. |
| Scan rate | Diagnostics, Bluetooth toggles and retries all consumed registrations. A 60 s recovery cooldown alone did not constrain their aggregate. | Persistent shared budget: 4 registrations / 35 s; code 6 blocks both paths 5 min. Repeated errors back off. Android/ColorOS quotas may differ. |
| Diagnostics | Logcat only, no durable export; kill/restart evidence could be lost. | Two rotating 512 KiB app-private files; manual SAF text export; no storage/Internet/provider permissions. |

The null-filter watchdog is a concrete implementation problem. Process suspension, Bluetooth
stack/firmware issues and ColorOS process/power restrictions remain plausible explanations for
the reported screen-on/reboot recovery, not confirmed causes. A reboot helping temporarily is
insufficient evidence to assign the fault specifically to the app or the radio.

## Android 16 and ColorOS

Android 16's documented foreground-service/job quota changes apply to WorkManager/JobScheduler/
DownloadManager jobs; this app uses none of them. They should not be presented as a universal
new BLE scanning ban. The connectedDevice FGS prerequisites and general background-start
restrictions still apply. The result receiver deliberately does not start a FGS from an
arbitrary scan delivery.

ColorOS has its own battery/background controls. On the actual phone, record the Android/API
and full build from the exported log; inspect this app's background activity, auto-launch and
battery optimization settings. Test the same route with allowed background activity and with
default settings, changing one variable at a time. Menu names vary by firmware; locking a task
in Recents is not proof that radio delivery or CPU scheduling is unrestricted. No vendor APIs
or automatic settings changes were added.

`neverForLocation` can filter some BLE beacons; this is a remaining constraint of retaining the
minimal permission set. A working scan with screen on alone does not prove this flag is the
cause. No location permission was added without vehicle evidence.

## Reproduction on a physical Android 16 phone

1. Install the same signed APK, open once, grant Nearby devices. Record build/version and
   battery settings. Keep a second scanner/phone near the car to independently confirm that it
   continues advertising the name Zeekr862.
2. Verify immediate MacroDroid action while interactive, including rotating MAC. Export a
   baseline log using **Экспорт диагностического журнала**.
3. Remove the UI task, turn screen off and leave unplugged/stationary for at least 1–2 hours,
   then overnight. Bring the car into range without touching the phone. Timestamp each trial
   externally; check the MacroDroid trigger log before opening Zeekr BLE.
4. With authorized ADB and a test device, record `adb shell dumpsys deviceidle`,
   `adb shell dumpsys bluetooth_manager` and
   `adb shell dumpsys activity services nodomain.freeyourgadget.gadgetbridge.zeekr`.
   For a controlled Doze test use `adb shell dumpsys battery unplug`,
   `adb shell dumpsys deviceidle force-idle`; repeat detection. Always restore with
   `adb shell dumpsys deviceidle unforce` and `adb shell dumpsys battery reset`.
   ADB traffic itself can affect idle, so also perform an unplugged real-idle trial.
5. Toggle Bluetooth OFF/ON without opening the app; repeat detection. Reboot with Bluetooth
   ON and OFF, unlock once, then test automatic recovery. Test package replacement using the
   same signing key.
6. Export a fresh journal. A process-exit/start discontinuity suggests lifecycle pressure;
   delayed checkGapMs without exit suggests CPU suspension; regular healthy checks with no
   Zeekr packets needs radio/controller/advertisement evidence. A logged ZEEKR_NEAR send with
   no MacroDroid reaction moves the investigation to broadcast reception/MacroDroid settings.
   The export action happens after the trial and cannot prove that the earlier screen-off
   state was healthy by itself.

No physical ColorOS/Android 16 or vehicle verification is claimed by the local unit tests.
The code remains compile/target API 34, minimum API 31. Robolectric tests exercise API 34.

## Local verification

`./gradlew :zeekr:assembleDebug :zeekr:testDebugUnitTest :zeekr:lintDebug --offline`
completed successfully: 28 tests, 0 failures/errors; lint 0 errors and 5 existing UI/manifest
warnings. Coverage includes real ScanFilter/PendingIntent arguments, immediate broadcasts with
rotating MACs, service-independent delivery, two simulated hours of screen-off silence without
restarts, Doze diagnostic suppression, Bluetooth OFF/ON, synchronous/asynchronous errors,
five-minute throttling backoff, shared start budget, orphan-registration stop, teardown,
permission grants, journal rotation and document-picker export.

The APK signature and packaged-manifest allowlist were verified: exactly five permissions
(BLUETOOTH_SCAN, BLUETOOTH_CONNECT, FOREGROUND_SERVICE,
FOREGROUND_SERVICE_CONNECTED_DEVICE, RECEIVE_BOOT_COMPLETED), one Activity, one Service,
two non-exported receivers and no providers. No phone was attached to ADB. GitHub publishing
was unavailable without authentication, so no successful Actions run is claimed for this build.

## Primary sources checked

- [BluetoothLeScanner: filters, screen-off behavior, PendingIntent and stop identity](https://developer.android.com/reference/android/bluetooth/le/BluetoothLeScanner)
- [Android BLE background discovery and rotating-address limitations](https://developer.android.com/develop/connectivity/bluetooth/ble/background)
- [Handler uptime and deep-sleep delay](https://developer.android.com/reference/android/os/Handler#postDelayed(java.lang.Runnable,%20long))
- [Doze and App Standby](https://developer.android.com/training/monitoring-device-state/doze-standby)
- [connectedDevice FGS prerequisites](https://developer.android.com/develop/background-work/services/fgs/service-types#connected-device)
- [Android 16 changes for all apps](https://developer.android.com/about/versions/16/behavior-changes-all)
- [AOSP historical scan window implementation, not a ColorOS quota contract](https://android.googlesource.com/platform/packages/apps/Bluetooth/+/1fdc7c1/src/com/android/bluetooth/gatt/AppScanStats.java)
- [OPPO support: ColorOS battery/background management](https://support.oppo.com/in/answer/?aid=2239893)
