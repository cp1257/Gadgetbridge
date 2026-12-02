package nodomain.freeyourgadget.gadgetbridge.zeekr;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Restores the scan service after an unlocked boot or an in-place app update. */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        DiagnosticLog.state(context, "BootReceiver: " + action + " received");
        if (!MainActivity.hasScanPermissions(context)) {
            DiagnosticLog.write(context, "BootReceiver: BLE permissions missing -> service not started");
            return;
        }
        try {
            DiagnosticLog.write(context, "BootReceiver: permissions granted -> starting BLEScanService");
            context.startForegroundService(new Intent(context, BLEScanService.class));
        } catch (IllegalStateException | SecurityException e) {
            DiagnosticLog.write(context, "BootReceiver: unable to start BLEScanService after " + action, e);
        }
    }
}
