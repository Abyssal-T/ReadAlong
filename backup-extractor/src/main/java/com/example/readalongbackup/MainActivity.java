package com.example.readalongbackup;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.content.pm.PackageManager;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import rikka.shizuku.Shizuku;

public final class MainActivity extends Activity {
    private static final int REQUEST_PERMISSION = 42;
    private static final int CREATE_FILE = 43;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private TextView status;
    private Button checkButton;
    private Button backupButton;
    private IBackupService backupService;
    private boolean serviceBound = false;

    private final Shizuku.OnRequestPermissionResultListener permissionListener = (requestCode, grantResult) -> {
        if (requestCode == REQUEST_PERMISSION) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) bindBackupService();
            else setStatus("Shizuku permission was not granted.");
        }
    };
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            backupService = IBackupService.Stub.asInterface(binder);
            setStatus("Connected. Check access before creating a backup.");
            checkButton.setEnabled(true);
            runAccessCheck();
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            backupService = null;
            setStatus("Shizuku helper disconnected. Reopen Shizuku and reconnect.");
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Shizuku.addRequestPermissionResultListener(permissionListener);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(32, 36, 32, 32);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView title = new TextView(this);
        title.setText("ReadAlong data backup");
        title.setTextSize(24);
        content.addView(title);
        TextView explanation = new TextView(this);
        explanation.setText("Copies ReadAlong's database, preferences, and app files into a local archive. It does not uninstall or update ReadAlong. ReadAlong will be force-stopped while the backup is made. The archive may include app settings and locally stored account/session data; keep it private.");
        explanation.setTextSize(16);
        explanation.setPadding(0, 24, 0, 24);
        content.addView(explanation);
        checkButton = new Button(this);
        checkButton.setText("1. Check ReadAlong access");
        checkButton.setOnClickListener(v -> connectAndCheck());
        content.addView(checkButton);
        backupButton = new Button(this);
        backupButton.setText("2. Create backup");
        backupButton.setEnabled(false);
        backupButton.setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/gzip");
            intent.putExtra(Intent.EXTRA_TITLE, "ReadAlong-data-backup.tar.gz");
            startActivityForResult(intent, CREATE_FILE);
        });
        content.addView(backupButton);
        status = new TextView(this);
        status.setText("Start Shizuku first, then check access.");
        status.setTextSize(14);
        status.setPadding(0, 24, 0, 0);
        content.addView(status);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        setContentView(scroll);
    }

    private void connectAndCheck() {
        if (!Shizuku.pingBinder()) {
            setStatus("Shizuku is not running. Start it from the Shizuku app, then return here.");
            return;
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            setStatus("Requesting Shizuku permission…");
            Shizuku.requestPermission(REQUEST_PERMISSION);
            return;
        }
        bindBackupService();
    }

    private void bindBackupService() {
        if (!Shizuku.pingBinder() || Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            setStatus("Shizuku is not ready or permission is missing.");
            return;
        }
        if (!serviceBound) {
            Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                    new ComponentName(getPackageName(), BackupUserService.class.getName()))
                    .daemon(false).processNameSuffix("backup").tag("readalong-data-backup").version(1);
            Shizuku.bindUserService(args, connection);
            serviceBound = true;
        }
        setStatus("Connecting to the privileged backup helper…");
    }

    private void runAccessCheck() {
        worker.execute(() -> {
            try {
                String result = backupService.checkTargetAccess();
                runOnUiThread(() -> {
                    setStatus(result);
                    boolean ok = result.startsWith("Access verified");
                    backupButton.setEnabled(ok);
                    if (!ok) setStatus(result + "\nDo not uninstall ReadAlong. This build may not allow run-as access.");
                });
            } catch (Exception e) {
                runOnUiThread(() -> setStatus("Access check failed: " + e.getMessage()));
            }
        });
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == CREATE_FILE && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri destination = data.getData();
            backupButton.setEnabled(false);
            setStatus("Stopping ReadAlong and copying its data… Keep this screen open.");
            worker.execute(() -> writeBackup(destination));
        }
    }

    private void writeBackup(Uri destination) {
        long total = 0;
        try {
            ParcelFileDescriptor source = backupService.createBackup();
            try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(source);
                 OutputStream out = getContentResolver().openOutputStream(destination, "w")) {
                if (out == null) throw new IllegalStateException("Could not open the selected destination.");
                byte[] buffer = new byte[64 * 1024];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    out.write(buffer, 0, n);
                    total += n;
                }
                out.flush();
            }
            long bytes = total;
            runOnUiThread(() -> {
                if (bytes > 1024) setStatus("Archive written (" + bytes + " bytes). Keep it safe. ReadAlong remains installed but stopped; reopen it when ready.");
                else setStatus("Backup was too small (" + bytes + " bytes). Treat it as failed; do not update or uninstall ReadAlong.");
                backupButton.setEnabled(bytes > 1024);
            });
        } catch (Exception e) {
            runOnUiThread(() -> {
                setStatus("Backup failed: " + e.getMessage() + "\nDo not update or uninstall ReadAlong.");
                backupButton.setEnabled(true);
            });
        }
    }

    private void setStatus(String message) {
        if (status != null) runOnUiThread(() -> status.setText(message));
    }

    @Override protected void onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permissionListener);
        if (serviceBound) {
            Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                    new ComponentName(getPackageName(), BackupUserService.class.getName()))
                    .daemon(false).processNameSuffix("backup").tag("readalong-data-backup").version(1);
            Shizuku.unbindUserService(args, connection, true);
        }
        worker.shutdown();
        super.onDestroy();
    }
}
