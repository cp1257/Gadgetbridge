package nodomain.freeyourgadget.gadgetbridge.zeekr;

import android.app.PendingIntent;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanResult;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import java.util.ArrayList;

/** Explicit, non-exported system scan destination; no service/Activity start is required for delivery. */
public class ScanResultReceiver extends BroadcastReceiver {
    static final String ACTION_RESULTS = "nodomain.freeyourgadget.gadgetbridge.zeekr.SCAN_RESULTS";

    static PendingIntent pendingIntent(Context context) {
        return PendingIntent.getBroadcast(context, 862,
                new Intent(context, ScanResultReceiver.class).setAction(ACTION_RESULTS),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_RESULTS.equals(intent.getAction())) return;
        try {
            if (!MainActivity.hasScanPermissions(context)) {
                DiagnosticLog.write(context, "PendingIntent result dropped: BLE permissions missing");
                return;
            }
            int error = intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, 0);
            if (error != 0) {
                DiagnosticLog.write(context, "PendingIntent scan failed: " + error);
                BLEScanService.scanDelivery(error);
                return;
            }
            ArrayList<ScanResult> results = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult.class)
                    : intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT);
            if (results == null) return;
            for (ScanResult result : results) {
                if (result == null || result.getScanRecord() == null
                        || !BLEScanService.DEVICE_NAME.equals(result.getScanRecord().getDeviceName())) continue;
                String address = result.getDevice().getAddress();
                // This guard supplements, rather than replaces, the real name-based system filter.
                context.sendBroadcast(new Intent(BLEScanService.ACTION_ZEEKR_NEAR)
                        .putExtra(BLEScanService.EXTRA_DEVICE_NAME, BLEScanService.DEVICE_NAME)
                        .putExtra(BLEScanService.EXTRA_DEVICE_ADDRESS, address)
                        .putExtra(BLEScanService.EXTRA_RSSI, result.getRssi()));
                DiagnosticLog.write(context, "BLE packet: Zeekr found: " + address + " RSSI=" + result.getRssi()
                        + " timestampNanos=" + result.getTimestampNanos() + " ZEEKR_NEAR broadcast sent"
                        + BLEScanService.scanPacketDelivered(result.getTimestampNanos()));
            }
        } catch (RuntimeException e) {
            DiagnosticLog.write(context, "Unable to process scan PendingIntent", e);
        }
    }
}
