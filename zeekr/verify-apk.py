"""Fail the build if a final APK adds permissions/components outside the scan-only app."""
import re
import subprocess
import sys

EXPECTED = {
    "android.permission.BLUETOOTH_SCAN",
    "android.permission.BLUETOOTH_CONNECT",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE",
    "android.permission.RECEIVE_BOOT_COMPLETED",
}

aapt, apk = sys.argv[1:]
permissions = subprocess.check_output([aapt, "dump", "permissions", apk], text=True)
actual = set(re.findall(r"uses-permission(?:-sdk-23)?: name='([^']+)'", permissions))
if actual != EXPECTED:
    raise SystemExit(f"Permission mismatch: extra={actual - EXPECTED}, missing={EXPECTED - actual}")
manifest = subprocess.check_output([aapt, "dump", "xmltree", apk, "AndroidManifest.xml"], text=True)
if re.search(r"E: (provider|uses-permission-sdk-23)\b", manifest):
    raise SystemExit("Unexpected provider or version-specific permission in APK")
receivers = re.findall(r"^( +)E: receiver\b[^\n]*\n((?:\1 +[^\n]*\n)*)", manifest, re.M)
expected_receivers = {
    "nodomain.freeyourgadget.gadgetbridge.zeekr.BootReceiver": [
        "android.intent.action.BOOT_COMPLETED", "android.intent.action.MY_PACKAGE_REPLACED"],
    "nodomain.freeyourgadget.gadgetbridge.zeekr.ScanResultReceiver": [],
}
if len(receivers) != len(expected_receivers):
    raise SystemExit("Expected exactly BootReceiver and ScanResultReceiver")
for _, receiver in receivers:
    names = re.findall(r'A: android:name\([^)]*\)="([^"]+)"', receiver)
    if not names or names[0] not in expected_receivers or names[1:] != expected_receivers.pop(names[0]):
        raise SystemExit(f"Unexpected receiver or intent filter: {names}")
    if not re.search(r'A: android:exported\([^)]*\)=\(type 0x12\)0x0', receiver):
        raise SystemExit("Scan/boot receivers must not be exported")
if len(re.findall(r"E: activity(?:-alias)?\b", manifest)) != 1:
    raise SystemExit("Expected exactly one scan-only launcher activity")
if len(re.findall(r"E: service\b", manifest)) != 1:
    raise SystemExit("Expected exactly one foreground BLE service")
for unwanted in ("GBApplication", "PermissionsActivity", "NotificationCollector", "ControlCenterv2"):
    if unwanted in manifest:
        raise SystemExit(f"Unexpected wearable component: {unwanted}")
for permission in sorted(actual):
    print(permission)
print("PASS: exactly five permissions, one activity, one service, two non-exported receivers, no providers.")
