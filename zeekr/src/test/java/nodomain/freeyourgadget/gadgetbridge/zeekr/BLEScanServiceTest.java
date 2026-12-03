package nodomain.freeyourgadget.gadgetbridge.zeekr;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.app.Application;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.*;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.widget.Button;
import android.view.View;
import android.view.ViewGroup;
import org.junit.*;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.robolectric.*;
import org.robolectric.annotation.*;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
@LooperMode(LooperMode.Mode.PAUSED)
public class BLEScanServiceTest {
    private Application app;
    private BLEScanService service;
    private BluetoothLeScanner scanner;
    private BluetoothAdapter adapter;
    private ScanCallback diagnostic;

    @Before public void setUp() {
        app = RuntimeEnvironment.getApplication();
        Shadows.shadowOf(app).grantPermissions(MainActivity.scanPermissions());
        Shadows.shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true);
        Shadows.shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(true);
        service = Robolectric.buildService(BLEScanService.class).create().get();
        scanner = mock(BluetoothLeScanner.class);
        adapter = mock(BluetoothAdapter.class);
        BluetoothManager manager = mock(BluetoothManager.class);
        when(manager.getAdapter()).thenReturn(adapter);
        when(adapter.isEnabled()).thenReturn(true);
        when(adapter.getBluetoothLeScanner()).thenReturn(scanner);
        ReflectionHelpers.setField(service, "bluetoothManager", manager);
        diagnostic = ReflectionHelpers.getField(service, "diagnosticCallback");
    }

    @After public void tearDown() { if (service != null) service.onDestroy(); }
    private void start() { assertEquals(BLEScanService.START_STICKY, service.onStartCommand(new Intent(), 0, 1)); }
    private void advance(long seconds) { Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds)); }
    private void advanceAfterDeepSleep(long seconds) {
        // ShadowLooper.idleFor sets the test clock and discards the simulated deep-sleep offset.
        // The PAUSED clock's sleep advances both counters and preserves that offset.
        SystemClock.sleep(Duration.ofSeconds(seconds).toMillis());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }
    private void screen(boolean off) {
        Shadows.shadowOf(app.getSystemService(PowerManager.class)).setIsInteractive(!off);
        state(new Intent(off ? Intent.ACTION_SCREEN_OFF : Intent.ACTION_SCREEN_ON));
    }
    private void state(Intent intent) {
        BroadcastReceiver receiver = ReflectionHelpers.getField(service, "stateReceiver");
        receiver.onReceive(service, intent);
    }
    private void error(int code) {
        BLEScanService.scanDelivery(code);
    }
    private void bluetooth(int state) {
        when(adapter.isEnabled()).thenReturn(state == BluetoothAdapter.STATE_ON);
        BroadcastReceiver receiver = ReflectionHelpers.getField(service, "bluetoothReceiver");
        receiver.onReceive(service, new Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(BluetoothAdapter.EXTRA_STATE, state));
    }
    private List<Intent> events(String action) {
        List<Intent> result = new ArrayList<>();
        for (Intent intent : Shadows.shadowOf(app).getBroadcastIntents())
            if (action.equals(intent.getAction())) result.add(intent);
        return result;
    }
    private ScanResult advertisement(String name, String mac, int rssi) {
        byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        byte[] data = new byte[bytes.length + 3];
        data[0] = (byte)(bytes.length + 1);
        data[1] = 9;
        System.arraycopy(bytes, 0, data, 2, bytes.length);
        ScanRecord record = ReflectionHelpers.callStaticMethod(ScanRecord.class, "parseFromBytes",
                ReflectionHelpers.ClassParameter.from(byte[].class, data));
        return new ScanResult(BluetoothAdapter.getDefaultAdapter().getRemoteDevice(mac), record, rssi,
                SystemClock.elapsedRealtimeNanos());
    }
    private void results(ScanResult... results) {
        new ScanResultReceiver().onReceive(app, new Intent(ScanResultReceiver.ACTION_RESULTS)
                .putParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT,
                        new ArrayList<>(Arrays.asList(results))));
    }

    @Test public void actualSystemNameFilterUsesExplicitMutableStablePendingIntent() {
        start();
        ArgumentCaptor<List<ScanFilter>> filters = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<ScanSettings> settings = ArgumentCaptor.forClass(ScanSettings.class);
        ArgumentCaptor<PendingIntent> intent = ArgumentCaptor.forClass(PendingIntent.class);
        verify(scanner).startScan(filters.capture(), settings.capture(), intent.capture());
        assertEquals(1, filters.getValue().size());
        assertEquals("Zeekr862", filters.getValue().get(0).getDeviceName());
        assertNull(filters.getValue().get(0).getDeviceAddress());
        assertEquals(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, settings.getValue().getCallbackType());
        assertEquals(ScanSettings.SCAN_MODE_LOW_LATENCY, settings.getValue().getScanMode());
        assertEquals(0, settings.getValue().getReportDelayMillis());
        assertEquals(ScanResultReceiver.pendingIntent(app), intent.getValue());
        Intent destination = Shadows.shadowOf(intent.getValue()).getSavedIntent();
        assertEquals(ScanResultReceiver.class.getName(), destination.getComponent().getClassName());
        assertFalse(intent.getValue().isImmutable());
        assertNotNull(Shadows.shadowOf(service).getLastForegroundNotification());
    }

    @Test public void immediateMacroDroidBroadcastsPreserveExtrasWithRotatingMacAndNoDebounce() {
        results(advertisement("Zeekr862", "01:02:03:04:05:06", -65),
                advertisement("Zeekr862", "01:02:03:04:05:06", -64),
                advertisement("Zeekr862", "11:12:13:14:15:16", -70));
        List<Intent> found = events(BLEScanService.ACTION_ZEEKR_NEAR);
        assertEquals(3, found.size());
        Intent last = found.get(2);
        assertEquals("Zeekr862", last.getStringExtra("EXTRA_DEVICE_NAME"));
        assertEquals("11:12:13:14:15:16", last.getStringExtra("EXTRA_DEVICE_ADDRESS"));
        assertEquals(-70, last.getIntExtra("EXTRA_RSSI", 0));
        assertNull(last.getPackage());
    }

    @Test public void resultReceiverDeliversWithoutRunningServiceOrActivity() {
        service.onDestroy();
        service = null;
        results(advertisement("Zeekr862", "11:12:13:14:15:16", -70));
        assertEquals(1, events(BLEScanService.ACTION_ZEEKR_NEAR).size());
        assertNull(Shadows.shadowOf(app).getNextStartedActivity());
        assertNull(Shadows.shadowOf(app).getNextStartedService());
    }

    @Test public void wrongNamesNullRecordsAndWrongActionsNeverMatch() {
        results(advertisement("zeekr862", "01:02:03:04:05:06", -65));
        results(new ScanResult(BluetoothAdapter.getDefaultAdapter().getRemoteDevice("01:02:03:04:05:06"), null, -65, 0));
        new ScanResultReceiver().onReceive(app, new Intent("wrong"));
        assertTrue(events(BLEScanService.ACTION_ZEEKR_NEAR).isEmpty());
    }

    @Test public void pendingIntentErrorIsLoggedAndDeliveredInProcessWithoutStartingUi() throws Exception {
        new ScanResultReceiver().onReceive(app, new Intent(ScanResultReceiver.ACTION_RESULTS)
                .putExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, 3));
        assertTrue(journal().contains("Main scan failed: 3"));
        assertTrue(events(BLEScanService.ACTION_ZEEKR_NEAR).isEmpty());
        assertNull(Shadows.shadowOf(app).getNextStartedActivity());
    }

    @Test public void twoHoursOfScreenOffSilenceRefreshExactlyEveryFourMinutes() {
        start();
        screen(true);
        for (int refreshes = 1; refreshes <= 30; refreshes++) {
            advance(239);
            verify(scanner, times(refreshes)).startScan(anyList(), any(), any(PendingIntent.class));
            advance(1);
            verify(scanner, times(refreshes + 1)).startScan(anyList(), any(), any(PendingIntent.class));
        }
        verify(scanner, never()).startScan(any(), any(), any(ScanCallback.class));
        verify(scanner, times(31)).stopScan(ScanResultReceiver.pendingIntent(app));
        assertTrue(events(BLEScanService.ACTION_ZEEKR_NEAR).isEmpty());
        assertTrue(events(BLEScanService.ACTION_SCANNER_ALIVE).isEmpty());
        assertTrue(events(BLEScanService.ACTION_SCANNER_RESTART).isEmpty());
    }

    @Test public void screenOnRefreshReplacesMainRegistrationAndDiagnosticsStayAvailable() {
        start();
        advance(239);
        verify(scanner, times(1)).startScan(anyList(), any(), any(PendingIntent.class));
        advance(1);
        verify(scanner, times(2)).startScan(anyList(), any(), any(PendingIntent.class));
        verify(scanner, atLeastOnce()).startScan(isNull(), any(ScanSettings.class), same(diagnostic));
        org.mockito.InOrder order = inOrder(scanner);
        PendingIntent destination = ScanResultReceiver.pendingIntent(app);
        order.verify(scanner).stopScan(destination);
        order.verify(scanner).startScan(anyList(), any(), eq(destination));
        order.verify(scanner).stopScan(destination);
        order.verify(scanner).startScan(anyList(), any(), eq(destination));
        assertTrue(events(BLEScanService.ACTION_ZEEKR_NEAR).isEmpty());
        assertTrue(events(BLEScanService.ACTION_SCANNER_RESTART).isEmpty());
    }

    @Test public void longDeepSleepCoalescesMissedDeadlinesAndStartsFreshInterval() throws Exception {
        start();
        screen(true);
        long uptimeBefore = SystemClock.uptimeMillis();
        long elapsedBefore = SystemClock.elapsedRealtime();
        ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(19));
        assertEquals(uptimeBefore, SystemClock.uptimeMillis());
        assertEquals(19 * 60_000L, SystemClock.elapsedRealtime() - elapsedBefore);
        verify(scanner, times(1)).startScan(anyList(), any(), any(PendingIntent.class));

        screen(false); // The process gets a screen event before its uptime-based timers expire.
        verify(scanner, times(2)).startScan(anyList(), any(), any(PendingIntent.class));
        assertTrue(journal().contains("overdueMs=900000"));
        advanceAfterDeepSleep(239);
        verify(scanner, times(2)).startScan(anyList(), any(), any(PendingIntent.class));
        advanceAfterDeepSleep(1);
        verify(scanner, times(3)).startScan(anyList(), any(), any(PendingIntent.class));
        assertTrue(events(BLEScanService.ACTION_SCANNER_RESTART).isEmpty());
    }

    @Test public void nextWatchdogCallbackRefreshesOverdueRegistrationWithScreenStillOff() {
        start();
        screen(true);
        Shadows.shadowOf(app.getSystemService(PowerManager.class)).setIsDeviceIdleMode(true);
        ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(9));
        clearInvocations(scanner);

        advanceAfterDeepSleep(30);
        verify(scanner).stopScan(ScanResultReceiver.pendingIntent(app));
        verify(scanner).startScan(anyList(), any(), any(PendingIntent.class));
        verify(scanner, never()).startScan(any(), any(), any(ScanCallback.class));
        assertTrue(events(BLEScanService.ACTION_SCANNER_RESTART).isEmpty());
    }

    @Test public void exhaustedBudgetDefersRefreshWithoutStoppingHealthyRegistration() {
        start();
        screen(true);
        advance(239);
        long now = SystemClock.elapsedRealtime();
        for (int i = 0; i < ScanStartBudget.MAX_STARTS; i++) {
            assertEquals(0, ScanStartBudget.acquire(app, now));
        }
        clearInvocations(scanner);

        advance(1);
        verifyNoInteractions(scanner);
        advance(34);
        verifyNoInteractions(scanner);
        advance(2);
        org.mockito.InOrder order = inOrder(scanner);
        PendingIntent destination = ScanResultReceiver.pendingIntent(app);
        order.verify(scanner).stopScan(destination);
        order.verify(scanner).startScan(anyList(), any(), eq(destination));
        verify(scanner).stopScan(destination);
        verify(scanner).startScan(anyList(), any(), eq(destination));
        assertTrue(events(BLEScanService.ACTION_SCANNER_RESTART).isEmpty());
    }

    @Test public void diagnosticThrottlingDefersRefreshWithoutInterruptingMain() {
        start();
        advance(210);
        diagnostic.onScanFailed(ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY);
        screen(true);
        clearInvocations(scanner);

        advance(299);
        verifyNoInteractions(scanner);
        advance(1);
        verify(scanner).stopScan(ScanResultReceiver.pendingIntent(app));
        verify(scanner).startScan(anyList(), any(), any(PendingIntent.class));
        assertTrue(events(BLEScanService.ACTION_SCANNER_RESTART).isEmpty());
    }

    @Test public void bluetoothOffCancelsRefreshAndBluetoothOnResetsItsDeadline() {
        start();
        screen(true);
        advance(239);
        bluetooth(BluetoothAdapter.STATE_OFF);
        clearInvocations(scanner);

        advance(1200);
        verifyNoInteractions(scanner);
        bluetooth(BluetoothAdapter.STATE_ON);
        verify(scanner, times(1)).startScan(anyList(), any(), any(PendingIntent.class));
        advance(239);
        verify(scanner, times(1)).startScan(anyList(), any(), any(PendingIntent.class));
        advance(1);
        verify(scanner, times(2)).startScan(anyList(), any(), any(PendingIntent.class));
        assertTrue(events(BLEScanService.ACTION_SCANNER_RESTART).isEmpty());
    }

    @Test public void failureBeforeRefreshWaitsForRecoveryThenRestartsFourMinuteInterval() {
        start();
        screen(true);
        advance(239);
        error(ScanCallback.SCAN_FAILED_INTERNAL_ERROR);
        advance(1);
        verify(scanner, times(1)).startScan(anyList(), any(), any(PendingIntent.class));
        advance(4);
        verify(scanner, times(2)).startScan(anyList(), any(), any(PendingIntent.class));
        assertEquals(1, events(BLEScanService.ACTION_SCANNER_RESTART).size());

        advance(239);
        verify(scanner, times(2)).startScan(anyList(), any(), any(PendingIntent.class));
        advance(1);
        verify(scanner, times(3)).startScan(anyList(), any(), any(PendingIntent.class));
        assertEquals(1, events(BLEScanService.ACTION_SCANNER_RESTART).size());
    }

    @Test public void failedPlannedRegistrationUsesEmergencyRecoveryWithRealError() {
        when(scanner.startScan(anyList(), any(), any(PendingIntent.class)))
                .thenReturn(0, ScanCallback.SCAN_FAILED_INTERNAL_ERROR, 0);
        start();
        screen(true);
        advance(240);
        verify(scanner, times(2)).startScan(anyList(), any(), any(PendingIntent.class));
        assertTrue(events(BLEScanService.ACTION_SCANNER_RESTART).isEmpty());
        advance(5);
        verify(scanner, times(3)).startScan(anyList(), any(), any(PendingIntent.class));
        List<Intent> restartEvents = events(BLEScanService.ACTION_SCANNER_RESTART);
        assertEquals(1, restartEvents.size());
        assertEquals(ScanCallback.SCAN_FAILED_INTERNAL_ERROR,
                restartEvents.get(0).getIntExtra(BLEScanService.EXTRA_ERROR_CODE, 0));
    }

    @Test public void failedStopDoesNotStartAnotherRegistrationOverTheOldOne() {
        start();
        screen(true);
        PendingIntent destination = ScanResultReceiver.pendingIntent(app);
        doThrow(new IllegalStateException("stop not completed")).doNothing()
                .when(scanner).stopScan(destination);

        advance(240);
        verify(scanner, times(1)).startScan(anyList(), any(), eq(destination));
        assertTrue(events(BLEScanService.ACTION_SCANNER_RESTART).isEmpty());
        advance(60);
        verify(scanner, times(2)).startScan(anyList(), any(), eq(destination));
    }

    @Test public void reappearingCarStillEmitsEachResultAndFirstPostRefreshPacketIsLogged() throws Exception {
        start();
        screen(true);
        advance(239);
        ScanResult queuedBeforeRefresh = advertisement("Zeekr862", "22:23:24:25:26:27", -72);
        advance(1);
        assertTrue(events(BLEScanService.ACTION_ZEEKR_NEAR).isEmpty());
        // A delivery queued by Android before the refresh still triggers the existing macro.
        results(queuedBeforeRefresh);
        assertFalse(journal().contains("firstAfterRefresh=true"));
        advance(2);
        results(advertisement("Zeekr862", "01:02:03:04:05:06", -65),
                advertisement("Zeekr862", "11:12:13:14:15:16", -70));

        List<Intent> found = events(BLEScanService.ACTION_ZEEKR_NEAR);
        assertEquals(3, found.size());
        assertEquals("22:23:24:25:26:27", found.get(0).getStringExtra("EXTRA_DEVICE_ADDRESS"));
        assertEquals("01:02:03:04:05:06", found.get(1).getStringExtra("EXTRA_DEVICE_ADDRESS"));
        assertEquals("11:12:13:14:15:16", found.get(2).getStringExtra("EXTRA_DEVICE_ADDRESS"));
        assertEquals("Zeekr862", found.get(2).getStringExtra("EXTRA_DEVICE_NAME"));
        assertEquals(-70, found.get(2).getIntExtra("EXTRA_RSSI", 0));
        assertNull(found.get(2).getPackage());
        assertTrue(events(BLEScanService.ACTION_SCANNER_ALIVE).isEmpty());
        assertTrue(events(BLEScanService.ACTION_SCANNER_RESTART).isEmpty());
        String exported = journal();
        assertTrue(exported.contains("reason=scheduled_4min"));
        assertTrue(exported.contains("previousAgeMs=240000"));
        assertTrue(exported.contains("gapMs="));
        assertTrue(exported.contains("sessionAgeMs=2000"));
        assertEquals(1, exported.split("firstAfterRefresh=true", -1).length - 1);
    }

    @Test public void diagnosticsRunOnlyWhileInteractiveAndNeverInterruptMain() {
        start();
        advance(30);
        verify(scanner).startScan(isNull(), any(ScanSettings.class), same(diagnostic));
        diagnostic.onScanResult(1, advertisement("Other", "11:12:13:14:15:16", -70));
        assertEquals(1, events(BLEScanService.ACTION_SCANNER_ALIVE).size());
        clearInvocations(scanner);
        screen(true);
        verify(scanner).stopScan(same(diagnostic));
        verify(scanner, never()).stopScan(any(PendingIntent.class));
        advance(3600);
        verify(scanner, never()).startScan(any(), any(), any(ScanCallback.class));
    }

    @Test public void dozeSuppressesDiagnosticsAndLogsPowerState() throws Exception {
        start();
        Shadows.shadowOf(app.getSystemService(PowerManager.class)).setIsDeviceIdleMode(true);
        advance(30);
        verify(scanner, never()).startScan(any(), any(), any(ScanCallback.class));
        assertTrue(journal().contains("doze=true"));
    }

    @Test public void initialBluetoothOffHasNoScansOrTimersAndOnRestores() {
        bluetooth(BluetoothAdapter.STATE_OFF);
        clearInvocations(scanner);
        start();
        advance(3600);
        verifyNoInteractions(scanner);
        assertNotNull(Shadows.shadowOf(service).getLastForegroundNotification());
        bluetooth(BluetoothAdapter.STATE_ON);
        verify(scanner).startScan(anyList(), any(), any(PendingIntent.class));
    }

    @Test public void bluetoothOffStopsBothRegistrationsAndCancelsFailureRecovery() {
        start();
        advance(30);
        error(3);
        clearInvocations(scanner);
        bluetooth(BluetoothAdapter.STATE_OFF);
        verify(scanner).stopScan(any(PendingIntent.class));
        verify(scanner).stopScan(same(diagnostic));
        clearInvocations(scanner);
        advance(3600);
        verifyNoInteractions(scanner);
        bluetooth(BluetoothAdapter.STATE_ON);
        verify(scanner).startScan(anyList(), any(), any(PendingIntent.class));
    }

    @Test public void explicitFailureRecoversAfterFiveSecondsWithErrorExtrasAndCooldown() {
        start();
        error(3);
        advance(4);
        verify(scanner, times(1)).startScan(anyList(), any(), any(PendingIntent.class));
        advance(1);
        verify(scanner, times(2)).startScan(anyList(), any(), any(PendingIntent.class));
        Intent restart = events(BLEScanService.ACTION_SCANNER_RESTART).get(0);
        assertEquals(3, restart.getIntExtra(BLEScanService.EXTRA_ERROR_CODE, 0));
        assertEquals("scan_failed", restart.getStringExtra(BLEScanService.EXTRA_RESTART_REASON));
        error(3);
        advance(59);
        assertEquals(1, events(BLEScanService.ACTION_SCANNER_RESTART).size());
        advance(1);
        assertEquals(2, events(BLEScanService.ACTION_SCANNER_RESTART).size());
    }

    @Test public void synchronousRegistrationFailureAlsoRecovers() {
        when(scanner.startScan(anyList(), any(), any(PendingIntent.class))).thenReturn(3, 0);
        start();
        advance(5);
        verify(scanner, times(2)).startScan(anyList(), any(), any(PendingIntent.class));
    }

    @Test public void throttlingCodeWaitsFiveMinutesAndSurvivesProcessStateRecreation() {
        start();
        error(ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY);
        advance(299);
        verify(scanner, times(1)).startScan(anyList(), any(), any(PendingIntent.class));
        assertTrue(app.getSharedPreferences("scan_budget", 0).getLong("blocked_until", 0) > 0);
        advance(1);
        verify(scanner, times(2)).startScan(anyList(), any(), any(PendingIntent.class));
    }

    @Test public void diagnosticFailureDoesNotRestartMain() {
        start();
        advance(30);
        diagnostic.onScanFailed(3);
        advance(30);
        verify(scanner, times(1)).startScan(anyList(), any(), any(PendingIntent.class));
        assertTrue(events(BLEScanService.ACTION_SCANNER_RESTART).isEmpty());
    }

    @Test public void repeatedUiAndBluetoothOnDoNotRegisterParallelMainSessions() {
        start();
        start();
        bluetooth(BluetoothAdapter.STATE_ON);
        verify(scanner, times(1)).startScan(anyList(), any(), any(PendingIntent.class));
    }

    @Test public void destroyStopsBothRegistrationsAndRemovesAllTimersAndReceivers() {
        start();
        advance(30);
        int receivers = Shadows.shadowOf(app).getRegisteredReceivers().size();
        clearInvocations(scanner);
        service.onDestroy();
        service = null;
        verify(scanner).stopScan(any(PendingIntent.class));
        verify(scanner).stopScan(same(diagnostic));
        assertEquals(receivers - 2, Shadows.shadowOf(app).getRegisteredReceivers().size());
        clearInvocations(scanner);
        advance(3600);
        verifyNoInteractions(scanner);
    }

    @Test public void sharedBudgetRejectsFifthStartInWindowAndResetsAfterReboot() {
        long now = android.os.SystemClock.elapsedRealtime();
        for (int i = 0; i < 4; i++) assertEquals(0, ScanStartBudget.acquire(app, now));
        assertTrue(ScanStartBudget.acquire(app, now) > 0);
        assertEquals(0, ScanStartBudget.acquire(app, now + 35_001));
        Settings.Global.putInt(app.getContentResolver(), Settings.Global.BOOT_COUNT, 99);
        assertEquals(0, ScanStartBudget.acquire(app, now));
    }

    @Test public void bootAndPackageUpdateStartOnlyWithBothPermissions() {
        BootReceiver receiver = new BootReceiver();
        receiver.onReceive(app, new Intent(Intent.ACTION_BOOT_COMPLETED));
        assertNotNull(Shadows.shadowOf(app).getNextStartedService());
        receiver.onReceive(app, new Intent(Intent.ACTION_MY_PACKAGE_REPLACED));
        assertNotNull(Shadows.shadowOf(app).getNextStartedService());
        Shadows.shadowOf(app).denyPermissions(MainActivity.scanPermissions()[0]);
        receiver.onReceive(app, new Intent(Intent.ACTION_BOOT_COMPLETED));
        assertNull(Shadows.shadowOf(app).getNextStartedService());
    }

    @Test public void onlyDiagnosticExportButtonExistsAndClosingActivityKeepsScan() {
        start();
        org.robolectric.android.controller.ActivityController<MainActivity> controller =
                Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity activity = controller.get();
        List<Button> buttons = new ArrayList<>();
        collectButtons(activity.getWindow().getDecorView(), buttons);
        assertEquals(1, buttons.size());
        assertEquals("Экспорт диагностического журнала", buttons.get(0).getText().toString());
        buttons.get(0).performClick();
        Intent export = Shadows.shadowOf(activity).getNextStartedActivity();
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, export.getAction());
        assertEquals("text/plain", export.getType());
        clearInvocations(scanner);
        controller.pause().stop().destroy();
        assertNull(Shadows.shadowOf(app).getNextStoppedService());
        verifyNoInteractions(scanner);
    }
    private void collectButtons(View view, List<Button> buttons) {
        if (view instanceof Button) buttons.add((Button)view);
        if (view instanceof ViewGroup)
            for (int i = 0; i < ((ViewGroup)view).getChildCount(); i++)
                collectButtons(((ViewGroup)view).getChildAt(i), buttons);
    }
    private String journal() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        DiagnosticLog.export(app, output);
        return output.toString("UTF-8");
    }

    @Test public void journalSurvivesRotationAndIncludesPacketsIntentsAndPower() throws Exception {
        DiagnosticLog.write(app, "old-session-marker");
        File current = new File(app.getFilesDir(), "ble-current.log");
        try (RandomAccessFile file = new RandomAccessFile(current, "rw")) { file.setLength(DiagnosticLog.MAX_BYTES); }
        results(advertisement("Zeekr862", "11:12:13:14:15:16", -70));
        String exported = journal();
        assertTrue(exported.contains("old-session-marker"));
        assertTrue(exported.contains("ZEEKR_NEAR broadcast sent"));
        assertTrue(exported.contains("interactive="));
        assertTrue(current.length() <= DiagnosticLog.MAX_BYTES);
        assertTrue(new File(app.getFilesDir(), "ble-previous.log").length() <= DiagnosticLog.MAX_BYTES);
    }

    @Test public void screenOffPendingIntentResultsStillReachMacroDroid() {
        start();
        screen(true);
        results(advertisement("Zeekr862", "11:12:13:14:15:16", -70));
        assertEquals(1, events(BLEScanService.ACTION_ZEEKR_NEAR).size());
        assertTrue(events(BLEScanService.ACTION_SCANNER_RESTART).isEmpty());
    }

    @Test public void taskRemovalDoesNotStopPrimaryScan() {
        start();
        clearInvocations(scanner);
        service.onTaskRemoved(new Intent());
        verifyNoInteractions(scanner);
    }

    @Test public void diagnosticThrottlingProtectsMainRecoveryBudgetToo() {
        start();
        advance(30);
        diagnostic.onScanFailed(ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY);
        error(3);
        advance(299);
        verify(scanner, times(1)).startScan(anyList(), any(), any(PendingIntent.class));
        advance(1);
        verify(scanner, times(2)).startScan(anyList(), any(), any(PendingIntent.class));
    }

    @Test public void orphanPendingIntentIsStoppedBeforeReplacementRegistration() {
        start();
        org.mockito.InOrder order = inOrder(scanner);
        order.verify(scanner).stopScan(ScanResultReceiver.pendingIntent(app));
        order.verify(scanner).startScan(anyList(), any(), eq(ScanResultReceiver.pendingIntent(app)));
    }

    @Test public void foreignDiagnosticDevicesOnlyAppearInAliveBroadcastNotPersistentJournal() throws Exception {
        start();
        advance(30);
        diagnostic.onScanResult(1, advertisement("ForeignName", "11:12:13:14:15:16", -70));
        assertEquals("11:12:13:14:15:16", events(BLEScanService.ACTION_SCANNER_ALIVE).get(0)
                .getStringExtra(BLEScanService.EXTRA_DEVICE_ADDRESS));
        assertFalse(journal().contains("ForeignName"));
        assertFalse(journal().contains("11:12:13:14:15:16"));
    }

    @Test public void exportDoesNotHoldJournalLockWhileWritingDocumentProvider() throws Exception {
        DiagnosticLog.export(app, new OutputStream() {
            @Override public void write(int value) { assertFalse(Thread.holdsLock(DiagnosticLog.class)); }
            @Override public void write(byte[] bytes, int offset, int count) {
                assertFalse(Thread.holdsLock(DiagnosticLog.class));
            }
        });
    }

    @Test public void journalKeepsExceptionDetails() throws Exception {
        DiagnosticLog.write(app, "registration exception", new IllegalStateException("test scanner unavailable"));
        assertTrue(journal().contains("java.lang.IllegalStateException: test scanner unavailable"));
    }

    @Test public void nearbyPermissionGrantStartsServiceAndDeniedReceiverCannotSendZeekrNear() {
        Shadows.shadowOf(app).denyPermissions(MainActivity.scanPermissions());
        org.robolectric.android.controller.ActivityController<MainActivity> controller =
                Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity activity = controller.get();
        assertArrayEquals(MainActivity.scanPermissions(),
                Shadows.shadowOf(activity).getLastRequestedPermission().requestedPermissions);
        assertNull(Shadows.shadowOf(activity).getNextStartedService());
        results(advertisement("Zeekr862", "11:12:13:14:15:16", -70));
        assertTrue(events(BLEScanService.ACTION_ZEEKR_NEAR).isEmpty());
        Shadows.shadowOf(app).grantPermissions(MainActivity.scanPermissions());
        activity.onRequestPermissionsResult(1, MainActivity.scanPermissions(), new int[]{0, 0});
        assertNotNull(Shadows.shadowOf(activity).getNextStartedService());
        controller.pause().stop().destroy();
    }
}
