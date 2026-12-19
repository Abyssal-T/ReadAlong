# ReadAlong Data Backup Helper

This is a separate Android APK. It does not replace, update, or uninstall ReadAlong.

## What it backs up

For the GitHub debug build (package ID com.example.readalong), it copies these private app-data folders into a gzip-compressed tar archive:

- databases/ — includes the Room database and any SQLite WAL/SHM files
- shared_prefs/
- files/ — includes locally stored app files such as imported content, if ReadAlong stores them there

The helper verifies that the resulting gzip archive is readable and that it contains databases/readalong.db before saving it.

The archive can contain private app settings and session data. Keep it private; do not upload it publicly.

## Requirements

- The installed ReadAlong build must be the debuggable GitHub APK with package ID com.example.readalong.
- Shizuku must be installed and running.
- On a non-rooted device, start Shizuku using Android Wireless debugging.
- Grant the helper Shizuku permission when prompted.

The helper tests run-as com.example.readalong first. If this check fails, it will not enable the backup button. Do not uninstall ReadAlong or clear its storage if the check fails.

## Use

1. Start Shizuku.
2. Open ReadAlong Backup.
3. Tap **Check ReadAlong access** and wait for the access check to pass.
4. Tap **Create backup** and save ReadAlong-data-backup.tar.gz somewhere safe.
5. Reopen ReadAlong after the backup finishes.

A successful archive can be imported by newer ReadAlong builds that include legacy TAR.GZ restore support: open Settings → Restore full backup and select the saved archive. The importer validates the TAR headers and SQLite databases, merges WAL data safely, restores app-private files and DataStore settings, and intentionally skips shared_prefs and downloaded model weights. Cloud credentials must be entered again because their Android Keystore keys cannot be transferred.

## Build

GitHub Actions workflow: .github/workflows/readalong-backup-extractor.yml

Gradle task: :backup-extractor:assembleDebug

Artifact name: readalong-backup-extractor
