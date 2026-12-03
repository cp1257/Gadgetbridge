package nodomain.freeyourgadget.gadgetbridge.zeekr;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import java.util.Collections;
import java.util.List;
import java.lang.ref.WeakReference;

/** Persistent name-filtered PendingIntent scan, owned by a connectedDevice foreground service. */
public class BLEScanService extends Service {
    public static final String ACTION_ZEEKR_NEAR = "nodomain.freeyourgadget.gadgetbridge.ZEEKR_NEAR";
    public static final String ACTION_SCANNER_ALIVE = "nodomain.freeyourgadget.gadgetbridge.BLE_SCANNER_ALIVE";
    public static final String ACTION_SCANNER_RESTART = "nodomain.freeyourgadget.gadgetbridge.BLE_SCANNER_RESTART";
    public static final String EXTRA_DEVICE_NAME = "EXTRA_DEVICE_NAME";
    public static final String EXTRA_DEVICE_ADDRESS = "EXTRA_DEVICE_ADDRESS";
    public static final String EXTRA_RSSI = "EXTRA_RSSI";
    public static final String EXTRA_RESTART_REASON = "EXTRA_RESTART_REASON";
    public static final String EXTRA_TIMESTAMP = "EXTRA_TIMESTAMP";
    public static final String EXTRA_ERROR_CODE = "EXTRA_ERROR_CODE";
    static final String DEVICE_NAME = "Zeekr862";
    private static WeakReference<BLEScanService> liveService = new WeakReference<>(null);
    private static final long CHECK_INTERVAL = 30_000;
    private static final long DIAGNOSTIC_DURATION = 5_000;
    private static final long RESTART_COOLDOWN = 60_000;
    static final long MAIN_REFRESH_INTERVAL_MS = 240_000;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable watchdogCheck = this::checkScanner;
    private final Runnable diagnosticEnd = this::stopDiagnostic;
    private final Runnable failureRetry = this::recoverScan;
    private final Runnable mainRefresh = this::refreshMainScanIfDue;
    private BluetoothManager bluetoothManager;
    private BluetoothLeScanner scanner;
    private boolean destroyed;
    private boolean receiverRegistered;
    private boolean stateReceiverRegistered;
    private boolean bluetoothOff;
    private boolean mainScanStarted;
    private boolean foregroundReady;
    private boolean diagnosticActive;
    private boolean diagnosticSawDevice;
    private long lastCheck;
    private long lastZeekrSeen = -1;
    private long lastRecovery = -RESTART_COOLDOWN;
    private long mainRegisteredAt;
    private long mainStartRequestedNanos;
    private long refreshNotBefore;
    private long refreshGapStartedAt = -1;
    private boolean awaitingFirstAfterRefresh;
    private int failureCount;
    private Integer lastErrorCode;

    private final ScanCallback diagnosticCallback = new ScanCallback() {
        @Override public void onScanResult(int type, ScanResult result) {
            if (!diagnosticActive || destroyed) return;
            if (!diagnosticSawDevice) {
                diagnosticSawDevice = true;
                Intent alive = new Intent(ACTION_SCANNER_ALIVE)
                        .putExtra(EXTRA_DEVICE_ADDRESS, result.getDevice().getAddress())
                        .putExtra(EXTRA_RSSI, result.getRssi());
                if (result.getScanRecord() != null && result.getScanRecord().getDeviceName() != null)
                    alive.putExtra(EXTRA_DEVICE_NAME, result.getScanRecord().getDeviceName());
                sendBroadcast(alive);
                log("Diagnostic BLE packet; BLE_SCANNER_ALIVE broadcast sent RSSI=" + result.getRssi());
            }
        }
        @Override public void onBatchScanResults(List<ScanResult> results) {
            for (ScanResult result : results) onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, result);
        }
        @Override public void onScanFailed(int code) {
            log("Diagnostic onScanFailed: " + code + "; main PendingIntent scan unchanged");
            stopDiagnostic();
            // Throttling applies to the app, not just this callback.
            if (code == ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY) {
                postponeStarts(300_000);
            }
        }
    };

    private final BroadcastReceiver bluetoothReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (destroyed || !BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) return;
            int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
            log("Bluetooth state=" + state);
            if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                waitForBluetooth();
            } else if (state == BluetoothAdapter.STATE_ON && (bluetoothOff || !mainScanStarted)) {
                bluetoothOff = false;
                log("Bluetooth ON -> restoring scan");
                startZeekrScan();
                scheduleCheck();
            }
        }
    };

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (destroyed) return;
            String action = intent.getAction();
            DiagnosticLog.state(context, "Power/screen event=" + action);
            if (!diagnosticsAllowed()) stopDiagnostic();
            refreshMainScanIfDue();
        }
    };

    static void scanDelivery(int error) {
        BLEScanService service = liveService.get();
        if (service == null || service.destroyed || error == 0) return;
        service.scanFailed(error);
    }

    static String scanPacketDelivered(long timestampNanos) {
        BLEScanService service = liveService.get();
        if (service == null || service.destroyed) return " sessionAgeMs=unknown";
        long now = SystemClock.elapsedRealtime();
        service.lastZeekrSeen = now;
        if (!service.mainScanStarted) return " sessionAgeMs=unknown";
        boolean current = timestampNanos >= service.mainStartRequestedNanos
                && timestampNanos <= SystemClock.elapsedRealtimeNanos();
        if (current) service.failureCount = 0;
        String details = " sessionAgeMs=" + (current ? (now - service.mainRegisteredAt) : "unknown");
        if (current) {
            long packetAge = Math.max(0, timestampNanos / 1_000_000 - service.mainRegisteredAt);
            details += " sessionAgeAtPacketMs=" + packetAge;
        }
        if (current && service.awaitingFirstAfterRefresh) {
            service.awaitingFirstAfterRefresh = false;
            details += " firstAfterRefresh=true";
        }
        // A delivery can be the first callback after a long sleep. Finish the current intent first.
        if (now >= service.nextRefreshAt()) service.scheduleMainRefresh();
        return details;
    }

    @Override public void onCreate() {
        super.onCreate();
        DiagnosticLog.state(this, "Service created");
        DiagnosticLog.previousExit(this);
        if (!MainActivity.hasScanPermissions(this)) {
            log("Service startup aborted: BLE permissions missing");
            stopSelf();
            return;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("zeekr_scan", "Zeekr BLE scan",
                NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification notification = new Notification.Builder(this, "zeekr_scan")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth).setContentTitle("Zeekr BLE")
                .setContentText("Поиск Zeekr862 в фоне").setContentIntent(open).setOngoing(true).build();
        try {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            foregroundReady = true;
        } catch (RuntimeException e) {
            DiagnosticLog.write(this, "Foreground promotion failed; scanning not started", e);
            stopSelf();
            return;
        }
        log("Foreground service started: connectedDevice; notification posted");
        registerRuntimeReceiver(bluetoothReceiver, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), true);
        receiverRegistered = true;
        IntentFilter states = new IntentFilter();
        states.addAction(Intent.ACTION_SCREEN_ON);
        states.addAction(Intent.ACTION_SCREEN_OFF);
        states.addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED);
        states.addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        registerRuntimeReceiver(stateReceiver, states, false);
        stateReceiverRegistered = true;
        bluetoothManager = getSystemService(BluetoothManager.class);
        bluetoothOff = !bluetoothEnabled();
        liveService = new WeakReference<>(this);
    }

    // Both filters contain only protected platform broadcasts; flags are supplied on API 33+.
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private void registerRuntimeReceiver(BroadcastReceiver receiver, IntentFilter filter, boolean exported) {
        if (Build.VERSION.SDK_INT >= 33)
            registerReceiver(receiver, filter, exported ? Context.RECEIVER_EXPORTED : Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(receiver, filter);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        log("Service start command: " + (intent == null ? "START_STICKY recovery" : intent.getAction()));
        if (!foregroundReady || !MainActivity.hasScanPermissions(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!bluetoothEnabled()) waitForBluetooth();
        else {
            bluetoothOff = false;
            startZeekrScan();
            refreshMainScanIfDue();
            scheduleCheck();
        }
        return START_STICKY;
    }

    @SuppressLint("MissingPermission")
    private boolean bluetoothEnabled() {
        BluetoothAdapter adapter = bluetoothManager == null ? null : bluetoothManager.getAdapter();
        return adapter != null && adapter.isEnabled();
    }

    private void waitForBluetooth() {
        bluetoothOff = true;
        handler.removeCallbacks(watchdogCheck);
        handler.removeCallbacks(failureRetry);
        handler.removeCallbacks(mainRefresh);
        stopDiagnostic();
        stopMainScan();
        scanner = null;
        refreshGapStartedAt = -1;
        log("Bluetooth OFF: scans and pending recovery stopped; foreground service waiting");
        status("Ожидание включения Bluetooth");
    }

    private boolean diagnosticsAllowed() {
        PowerManager power = getSystemService(PowerManager.class);
        return power.isInteractive() && !power.isDeviceIdleMode() && !power.isPowerSaveMode();
    }

    private void scheduleCheck() {
        handler.removeCallbacks(watchdogCheck);
        if (!destroyed && !bluetoothOff) handler.postDelayed(watchdogCheck, CHECK_INTERVAL);
    }

    @SuppressLint("MissingPermission")
    private void checkScanner() {
        if (destroyed || bluetoothOff) return;
        if (!MainActivity.hasScanPermissions(this)) { stopSelf(); return; }
        if (!bluetoothEnabled()) { waitForBluetooth(); return; }
        long now = SystemClock.elapsedRealtime();
        DiagnosticLog.state(this, "Watchdog: registered=" + mainScanStarted + " sinceZeekrMs="
                + (lastZeekrSeen < 0 ? -1 : now - lastZeekrSeen)
                + " checkGapMs=" + (lastCheck == 0 ? -1 : now - lastCheck));
        lastCheck = now;
        scheduleCheck();
        refreshMainScanIfDue();
        if (!mainScanStarted) {
            if (!handler.hasCallbacks(failureRetry)) scheduleRecovery(5000);
            return;
        }
        if (!diagnosticsAllowed()) {
            log("Diagnostic skipped: screen off/Doze/power saver; silence is not scanner failure");
            return;
        }
        if (diagnosticActive || scanner == null || startsBlockedFor() > 0) return;
        long delay = ScanStartBudget.acquire(this, SystemClock.elapsedRealtime());
        if (delay > 0) { log("Diagnostic skipped: shared start budget delayMs=" + delay); return; }
        diagnosticSawDevice = false;
        diagnosticActive = true;
        handler.postDelayed(diagnosticEnd, DIAGNOSTIC_DURATION);
        try {
            scanner.startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .setReportDelay(0).setLegacy(false).build(), diagnosticCallback);
            log("Diagnostic scan started (interactive only), durationMs=" + DIAGNOSTIC_DURATION);
        } catch (RuntimeException e) {
            DiagnosticLog.write(this, "Diagnostic start failed; main scan unchanged", e);
            stopDiagnostic();
        }
    }

    private void scanFailed(int code) {
        if (destroyed) return;
        log("Main scan failed: " + code);
        mainScanStarted = false;
        handler.removeCallbacks(mainRefresh);
        lastErrorCode = code;
        failureCount = Math.min(failureCount + 1, 7);
        if (!MainActivity.hasScanPermissions(this)) { stopSelf(); return; }
        if (!bluetoothEnabled()) { waitForBluetooth(); return; }
        if (code == ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY) postponeStarts(300_000);
        long backoff = Math.min(300_000, 5000L << (failureCount - 1));
        scheduleRecovery(Math.max(backoff, RESTART_COOLDOWN - (SystemClock.elapsedRealtime() - lastRecovery)));
    }

    // A throttling response blocks both scan paths across process recreation, not just the next callback.
    @SuppressLint("ApplySharedPref") // Persist before another process incarnation can start scans.
    private void postponeStarts(long delay) {
        getSharedPreferences("scan_budget", MODE_PRIVATE).edit()
                .putLong("blocked_until", SystemClock.elapsedRealtime() + delay)
                .putInt("blocked_boot", ScanStartBudget.bootCount(this)).commit();
    }

    private long startsBlockedFor() {
        android.content.SharedPreferences prefs = getSharedPreferences("scan_budget", MODE_PRIVATE);
        int boot = ScanStartBudget.bootCount(this);
        return prefs.getInt("blocked_boot", -2) == boot
                ? Math.max(0, prefs.getLong("blocked_until", 0) - SystemClock.elapsedRealtime()) : 0;
    }

    private void scheduleRecovery(long delay) {
        if (destroyed || bluetoothOff || handler.hasCallbacks(failureRetry)) return;
        delay = Math.max(delay, startsBlockedFor());
        log("Recovery scheduled delayMs=" + delay + " error=" + lastErrorCode);
        status("Ожидание восстановления BLE");
        handler.postDelayed(failureRetry, Math.max(1, delay));
    }

    private void recoverScan() {
        if (destroyed || bluetoothOff) return;
        if (!bluetoothEnabled()) { waitForBluetooth(); return; }
        long delay = Math.max(startsBlockedFor(), RESTART_COOLDOWN - (SystemClock.elapsedRealtime() - lastRecovery));
        if (delay > 0) { scheduleRecovery(delay); return; }
        lastRecovery = SystemClock.elapsedRealtime();
        stopDiagnostic();
        Intent event = new Intent(ACTION_SCANNER_RESTART).putExtra(EXTRA_RESTART_REASON, "scan_failed")
                .putExtra(EXTRA_TIMESTAMP, System.currentTimeMillis());
        if (lastErrorCode != null) event.putExtra(EXTRA_ERROR_CODE, lastErrorCode.intValue());
        sendBroadcast(event);
        log("BLE_SCANNER_RESTART broadcast sent: explicit failure recovery");
        startZeekrScan();
    }

    private long nextRefreshAt() {
        return Math.max(mainRegisteredAt + MAIN_REFRESH_INTERVAL_MS, refreshNotBefore);
    }

    private void scheduleMainRefresh() {
        handler.removeCallbacks(mainRefresh);
        if (!destroyed && !bluetoothOff && mainScanStarted && !handler.hasCallbacks(failureRetry)) {
            handler.postDelayed(mainRefresh, Math.max(0, nextRefreshAt() - SystemClock.elapsedRealtime()));
        }
    }

    private void refreshMainScanIfDue() {
        if (destroyed || bluetoothOff || !mainScanStarted || handler.hasCallbacks(failureRetry)) return;
        long now = SystemClock.elapsedRealtime();
        if (now < nextRefreshAt()) return;
        if (!MainActivity.hasScanPermissions(this)) { stopSelf(); return; }
        if (!bluetoothEnabled()) { waitForBluetooth(); return; }
        long delay = startsBlockedFor();
        if (delay == 0) delay = ScanStartBudget.acquire(this, now);
        if (delay > 0) {
            deferMainRefresh(delay, "start budget");
            return;
        }
        registerMainScan(true);
    }

    private void deferMainRefresh(long delay, String reason) {
        refreshNotBefore = SystemClock.elapsedRealtime() + delay;
        log("Main scan refresh deferred: " + reason + " delayMs=" + delay);
        scheduleMainRefresh();
    }

    @SuppressLint("MissingPermission")
    private void startZeekrScan() {
        if (destroyed || mainScanStarted || handler.hasCallbacks(failureRetry)) return;
        if (!MainActivity.hasScanPermissions(this)) { stopSelf(); return; }
        if (!bluetoothEnabled()) { waitForBluetooth(); return; }
        long blocked = startsBlockedFor();
        if (blocked > 0) { scheduleRecovery(blocked); return; }
        long delay = ScanStartBudget.acquire(this, SystemClock.elapsedRealtime());
        if (delay > 0) { scheduleRecovery(delay); return; }
        registerMainScan(false);
    }

    @SuppressLint("MissingPermission")
    private void registerMainScan(boolean refresh) {
        long previousRegistration = mainRegisteredAt;
        long stopRequestedAt = -1;
        long previousAge = -1;
        boolean stopReturned = false;
        try {
            BluetoothAdapter adapter = bluetoothManager.getAdapter();
            BluetoothLeScanner newScanner = refresh ? scanner : adapter.getBluetoothLeScanner();
            if (newScanner == null) {
                if (refresh) deferMainRefresh(RESTART_COOLDOWN, "scanner unavailable");
                else scanFailed(ScanCallback.SCAN_FAILED_INTERNAL_ERROR);
                return;
            }
            PendingIntent delivery = ScanResultReceiver.pendingIntent(this);
            List<ScanFilter> filters = Collections.singletonList(new ScanFilter.Builder()
                    .setDeviceName(DEVICE_NAME).build());
            ScanSettings settings = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                    .setReportDelay(0).setLegacy(false).build();
            boolean offloadSupported = !refresh && adapter.isOffloadedFilteringSupported();
            // AOSP counts continuous scan time per app. Drop our auxiliary client before the main one.
            if (refresh) stopDiagnostic();
            // Stable PendingIntent identity also stops an orphan registration after process recreation.
            scanner = newScanner;
            stopRequestedAt = SystemClock.elapsedRealtime();
            previousAge = stopRequestedAt - previousRegistration;
            scanner.stopScan(delivery);
            stopReturned = true;
            mainScanStarted = false;
            if (refresh) refreshGapStartedAt = stopRequestedAt;
            long startRequestedNanos = SystemClock.elapsedRealtimeNanos();
            int result = scanner.startScan(filters, settings, delivery);
            long returnedAt = SystemClock.elapsedRealtime();
            if (refresh) {
                logMainRefresh(previousAge, returnedAt - stopRequestedAt, Integer.toString(result), result == 0);
            } else {
                log("Main PendingIntent startScan return=" + result + " systemNameFilter=" + DEVICE_NAME
                        + " offloadedFilteringSupported=" + offloadSupported);
            }
            if (result != 0) {
                scanFailed(result);
                return;
            }
            mainScanStarted = true;
            mainRegisteredAt = returnedAt;
            mainStartRequestedNanos = startRequestedNanos;
            refreshNotBefore = 0;
            awaitingFirstAfterRefresh = refreshGapStartedAt >= 0;
            if (!refresh && awaitingFirstAfterRefresh) {
                log("Main scan resumed after a refresh failure: gapMs=" + (returnedAt - refreshGapStartedAt));
            }
            refreshGapStartedAt = -1;
            scheduleMainRefresh();
            status("Сканирование Zeekr862 активно");
        } catch (RuntimeException e) {
            if (refresh && stopRequestedAt >= 0) {
                logMainRefresh(previousAge, SystemClock.elapsedRealtime() - stopRequestedAt, "exception", false);
            }
            DiagnosticLog.write(this, "Main PendingIntent registration exception; stopReturned=" + stopReturned, e);
            if (refresh && !stopReturned) deferMainRefresh(RESTART_COOLDOWN, "stop not confirmed");
            else scanFailed(ScanCallback.SCAN_FAILED_INTERNAL_ERROR);
        }
    }

    private void logMainRefresh(long previousAge, long duration, String result, boolean registered) {
        DiagnosticLog.state(this, "Main scan refresh: reason=scheduled_4min previousAgeMs=" + previousAge
                + " overdueMs=" + (previousAge - MAIN_REFRESH_INTERVAL_MS) + " return=" + result
                + (registered ? " gapMs=" : " attemptMs=") + duration);
    }

    @SuppressLint("MissingPermission")
    private void stopMainScan() {
        handler.removeCallbacks(mainRefresh);
        if (scanner != null) {
            try { scanner.stopScan(ScanResultReceiver.pendingIntent(this)); }
            catch (RuntimeException e) { DiagnosticLog.write(this, "Main scan stop exception", e); }
        }
        mainScanStarted = false;
        log("Main PendingIntent scan stopped");
    }

    @SuppressLint("MissingPermission")
    private void stopDiagnostic() {
        handler.removeCallbacks(diagnosticEnd);
        if (!diagnosticActive) return;
        diagnosticActive = false;
        if (scanner != null) {
            try { scanner.stopScan(diagnosticCallback); }
            catch (RuntimeException e) { DiagnosticLog.write(this, "Diagnostic stop exception", e); }
        }
        log("Diagnostic scan finished: sawDevice=" + diagnosticSawDevice + "; no timeout restart");
    }

    private void status(String text) {
        getSharedPreferences("zeekr", MODE_PRIVATE).edit().putString("status", text).apply();
    }
    private void log(String message) { DiagnosticLog.write(this, message); }

    @Override public void onTaskRemoved(Intent rootIntent) {
        log("Activity task removed; foreground service and scan retained");
        super.onTaskRemoved(rootIntent);
    }

    @Override public void onDestroy() {
        log("Service onDestroy: orderly shutdown (process kills may omit this event)");
        destroyed = true;
        if (liveService.get() == this) liveService.clear();
        handler.removeCallbacksAndMessages(null);
        stopDiagnostic();
        stopMainScan();
        if (receiverRegistered) unregisterReceiver(bluetoothReceiver);
        if (stateReceiverRegistered) unregisterReceiver(stateReceiver);
        status("Сервис остановлен");
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }
}
