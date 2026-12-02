package nodomain.freeyourgadget.gadgetbridge.zeekr;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

/** Bounded, app-private journal. Export is only through the user's document picker. */
final class DiagnosticLog {
    static final int MAX_BYTES = 512 * 1024;
    private static File file(Context context, String name) {
        return new File(context.getFilesDir(), name);
    }

    static synchronized void write(Context context, String message) {
        write(context, message, null);
    }

    static synchronized void write(Context context, String message, Throwable error) {
        String text = Instant.now() + " elapsed=" + SystemClock.elapsedRealtime()
                + " pid=" + android.os.Process.myPid() + " " + message
                + (error == null ? "" : "\n" + Log.getStackTraceString(error)) + "\n";
        Log.i("ZeekrBLE", message, error);
        try {
            File current = file(context, "ble-current.log");
            if (current.length() + text.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
                File previous = file(context, "ble-previous.log");
                if (previous.exists() && !previous.delete()) throw new IOException("Cannot rotate previous log");
                if (current.exists() && !current.renameTo(previous)) throw new IOException("Cannot rotate log");
            }
            try (FileOutputStream stream = new FileOutputStream(current, true)) {
                stream.write(text.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            Log.e("ZeekrBLE", "Diagnostic journal write failed", e);
        }
    }

    static void state(Context context, String event) {
        PowerManager power = context.getSystemService(PowerManager.class);
        write(context, event + " interactive=" + power.isInteractive()
                + " doze=" + power.isDeviceIdleMode() + " saver=" + power.isPowerSaveMode()
                + " batteryExempt=" + power.isIgnoringBatteryOptimizations(context.getPackageName())
                + " sdk=" + Build.VERSION.SDK_INT + " target=" + context.getApplicationInfo().targetSdkVersion
                + " device=" + Build.MANUFACTURER + "/" + Build.MODEL + " build=" + Build.DISPLAY);
    }

    static void previousExit(Context context) {
        try {
            for (ApplicationExitInfo exit : context.getSystemService(ActivityManager.class)
                    .getHistoricalProcessExitReasons(context.getPackageName(), 0, 1)) {
                write(context, "Previous process exit: reason=" + exit.getReason()
                        + " status=" + exit.getStatus() + " timestamp=" + exit.getTimestamp()
                        + " description=" + exit.getDescription());
            }
        } catch (RuntimeException e) {
            write(context, "Cannot read previous process exit", e);
        }
    }

    static void export(Context context, OutputStream output) throws IOException {
        if (output == null) throw new IOException("Document provider returned no output stream");
        ByteArrayOutputStream snapshot = new ByteArrayOutputStream();
        synchronized (DiagnosticLog.class) {
            snapshot.write(("Zeekr BLE diagnostic journal\nExported " + Instant.now()
                + "\nContains current Zeekr MAC addresses; share only intentionally.\n\n")
                .getBytes(StandardCharsets.UTF_8));
            for (String name : new String[]{"ble-previous.log", "ble-current.log"}) {
                File log = file(context, name);
                if (!log.exists()) continue;
                try (FileInputStream input = new FileInputStream(log)) {
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = input.read(buffer)) != -1) snapshot.write(buffer, 0, count);
                }
            }
        }
        snapshot.writeTo(output); // A slow document provider must not block scan logging.
    }
}
