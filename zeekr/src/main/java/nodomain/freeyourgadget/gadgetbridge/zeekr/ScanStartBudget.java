package nodomain.freeyourgadget.gadgetbridge.zeekr;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.annotation.SuppressLint;
import java.util.ArrayList;
import java.util.List;

/** Shared across both registrations and process recreation; conservative, not an OS quota guarantee. */
final class ScanStartBudget {
    static final long WINDOW_MS = 35_000;
    static final int MAX_STARTS = 4;

    @SuppressLint("ApplySharedPref") // Durability before registration is intentional and low-frequency.
    static synchronized long acquire(Context context, long now) {
        SharedPreferences prefs = context.getSharedPreferences("scan_budget", Context.MODE_PRIVATE);
        int boot = bootCount(context);
        List<Long> recent = new ArrayList<>();
        if (prefs.getInt("boot", -2) == boot) {
            for (String token : prefs.getString("starts", "").split(",")) {
                try {
                    long time = Long.parseLong(token);
                    if (time <= now && now - time < WINDOW_MS) recent.add(time);
                } catch (NumberFormatException ignored) {
                    // Empty or interrupted preference, never a scanner failure.
                }
            }
        }
        if (recent.size() >= MAX_STARTS) return WINDOW_MS - (now - recent.get(0)) + 1;
        recent.add(now);
        StringBuilder saved = new StringBuilder();
        for (long time : recent) saved.append(time).append(',');
        prefs.edit().putInt("boot", boot).putString("starts", saved.toString()).commit();
        return 0;
    }

    static int bootCount(Context context) {
        try {
            return Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
        } catch (RuntimeException e) {
            DiagnosticLog.write(context, "Cannot read boot counter; using monotonic budget fallback", e);
            return -1;
        }
    }
}
