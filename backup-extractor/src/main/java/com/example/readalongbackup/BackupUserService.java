package com.example.readalongbackup;

import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

public final class BackupUserService extends IBackupService.Stub {
    @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == 16777115) {
            System.exit(0);
            return true;
        }
        return super.onTransact(code, data, reply, flags);
    }

    private static final String TARGET = "com.example.readalong";
    private static final String DATA_DIR = "/data/user/0/" + TARGET;

    @Override public String checkTargetAccess() {
        try {
            Process p = new ProcessBuilder("run-as", TARGET, "id").start();
            byte[] out = readAll(p.getInputStream());
            byte[] err = readAll(p.getErrorStream());
            int code = p.waitFor();
            String stdout = new String(out).trim();
            String stderr = new String(err).trim();
            if (code != 0) return "run-as failed (" + code + "): " + stderr;
            if (!stdout.contains("uid=") || stdout.contains("uid=2000"))
                return "Unexpected run-as identity: " + stdout;
            Process db = new ProcessBuilder("run-as", TARGET, "ls", DATA_DIR + "/databases/readalong.db").start();
            String dbError = new String(readAll(db.getErrorStream())).trim();
            String dbOutput = new String(readAll(db.getInputStream())).trim();
            int dbCode = db.waitFor();
            if (dbCode != 0) return "App database not found: " + dbError;
            return "Access verified (" + stdout + "). Database: " + dbOutput;
        } catch (Exception e) {
            return "Access check error: " + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    @Override public ParcelFileDescriptor createBackup() throws RemoteException {
        try {
            Process stop = new ProcessBuilder("am", "force-stop", TARGET).start();
            int stopCode = stop.waitFor();
            if (stopCode != 0) throw new IOException("Could not stop ReadAlong (am exit " + stopCode + ")");
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            Thread writer = new Thread(() -> {
                try (OutputStream sink = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                    String archiveCommand = "cd " + DATA_DIR
                            + " && set -- databases"
                            + "; if [ -d shared_prefs ]; then set -- \"$@\" shared_prefs; fi"
                            + "; if [ -d files ]; then set -- \"$@\" files; fi"
                            + "; exec tar -czf - \"$@\"";
                    Process tar = new ProcessBuilder("run-as", TARGET, "sh", "-c", archiveCommand).start();
                    Thread errorDrain = new Thread(() -> {
                        try { readAll(tar.getErrorStream()); } catch (IOException ignored) {}
                    });
                    errorDrain.start();
                    try (InputStream source = tar.getInputStream()) {
                        byte[] buffer = new byte[64 * 1024];
                        int n;
                        while ((n = source.read(buffer)) != -1) sink.write(buffer, 0, n);
                        sink.flush();
                    }
                    tar.waitFor();
                    errorDrain.join();
                } catch (Exception ignored) {
                    try { pipe[1].close(); } catch (IOException alsoIgnored) {}
                }
            }, "ReadAlong-backup-stream");
            writer.start();
            return pipe[0];
        } catch (Exception e) {
            throw new RemoteException("Backup could not start: " + e.getMessage());
        }
    }

    private static byte[] readAll(InputStream input) throws IOException {
        try (InputStream in = input; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
            return out.toByteArray();
        }
    }
}
