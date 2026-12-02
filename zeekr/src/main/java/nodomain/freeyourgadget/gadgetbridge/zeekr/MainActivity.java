package nodomain.freeyourgadget.gadgetbridge.zeekr;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Button;
import android.widget.Toast;

/** The only entry point: no Gadgetbridge startup, permission overview or wearable features. */
public class MainActivity extends Activity {
    private static final int REQUEST_SCAN = 1;
    private static final int EXPORT_LOG = 2;
    private TextView status;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            status.setText(getSharedPreferences("zeekr", MODE_PRIVATE)
                    .getString("status", "Обнаружение выполняется автоматически"));
            handler.postDelayed(this, 1000);
        }
    };

    static String[] scanPermissions() {
        return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
    }

    static boolean hasScanPermissions(Context context) {
        for (String permission : scanPermissions()) {
            if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (24 * getResources().getDisplayMetrics().density);
        layout.setPadding(padding, padding, padding, padding);
        TextView title = new TextView(this);
        title.setText("Zeekr BLE · Zeekr862");
        title.setTextSize(24);
        layout.addView(title);
        status = new TextView(this);
        layout.addView(status);
        TextView description = new TextView(this);
        description.setText("Обнаружение выполняется автоматически. "
                + "При обнаружении Zeekr862 отправляется ZEEKR_NEAR для MacroDroid.");
        layout.addView(description);
        Button export = new Button(this);
        export.setText("Экспорт диагностического журнала");
        export.setOnClickListener(v -> {
            DiagnosticLog.state(this, "User requested journal export");
            startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain")
                    .putExtra(Intent.EXTRA_TITLE, "zeekr-ble-diagnostics.txt"), EXPORT_LOG);
        });
        layout.addView(export);
        setContentView(layout);
        if (!hasScanPermissions(this)) {
            // Only the permissions required by the automatic BLE service.
            requestPermissions(scanPermissions(), REQUEST_SCAN);
        }
    }

    private void ensureScanService() {
        if (hasScanPermissions(this)) {
            try {
                startForegroundService(new Intent(this, BLEScanService.class));
            } catch (IllegalStateException | SecurityException e) {
                DiagnosticLog.write(this, "Activity unable to start foreground service", e);
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != EXPORT_LOG || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Context context = getApplicationContext();
        android.net.Uri uri = data.getData();
        new Thread(() -> {
            boolean success = false;
            try (java.io.OutputStream output = context.getContentResolver().openOutputStream(uri, "wt")) {
                DiagnosticLog.export(context, output);
                success = true;
            } catch (java.io.IOException | RuntimeException e) {
                DiagnosticLog.write(context, "Journal export failed", e);
            }
            final boolean saved = success;
            runOnUiThread(() -> Toast.makeText(context,
                    saved ? "Журнал сохранён" : "Не удалось сохранить журнал", Toast.LENGTH_LONG).show());
        }, "zeekr-log-export").start();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQUEST_SCAN && hasScanPermissions(this)) {
            ensureScanService();
        } else if (requestCode == REQUEST_SCAN) {
            getSharedPreferences("zeekr", MODE_PRIVATE).edit()
                    .putString("status", "Для BLE-сканирования нужно разрешение на устройства поблизости").apply();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        ensureScanService();
        handler.removeCallbacks(refresh);
        handler.post(refresh);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(refresh);
        super.onPause();
    }
}
