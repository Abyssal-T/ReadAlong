# Full ReadAlong backup and restore

The Settings screen offers a separate **Full ReadAlong backup** in addition to per-audiobook project export. Restore accepts both the current checksummed ZIP format and the older Shizuku extractor's `ReadAlong-data-backup.tar.gz` format.

## Included

- Both Room databases, captured with SQLite `VACUUM INTO` snapshots.
- App-private files, including imported EPUBs, artwork, generator source books, generated audio, voice assets, and DataStore preferences.
- A manifest with file sizes, database schema versions, and SHA-256 checksums.

## Intentionally excluded

- Encrypted cloud credentials and Android Keystore keys. These are device-bound and must be re-entered when restoring on another device.
- For legacy TAR.GZ imports, all `shared_prefs/` files are intentionally skipped because they may contain ciphertext tied to the old device's Keystore. Current DataStore settings under `files/` are retained.
- A pending GitHub job's encryption key is device-bound. If that key is unavailable after reinstalling or moving to another phone, an already-submitted job may not be decryptable; rerun that chapter/export after restoring and saving a new key.
- Downloaded Qwen text-analysis and Qwen3-TTS model weights. They can be downloaded again.
- Debug/crash logs.
- Audio or documents referenced from outside ReadAlong's private app storage. Re-select those files after restoring if their original location is unavailable.

## Safety

1. Export snapshots each database and hashes the exact bytes written to the archive.
2. Restore first stages the archive, rejects path traversal, links, duplicate entries, and oversized data, verifies every ZIP checksum, and runs SQLite integrity/schema-version checks. Legacy TAR imports validate header checksums, safely checkpoint any SQLite WAL/journal sidecars, and then create the same staged restore manifest.
3. The confirmation screen explains what is not included.
4. Restore restarts the app. The application applies the staged restore before opening either Room database.
5. Existing app files and database files are copied to a rollback snapshot before replacement. If restore is interrupted, startup attempts rollback before retrying.
6. Keep the original backup until the restored library opens and has been checked.

Manual full backups require SQLite 3.27 or newer for `VACUUM INTO` snapshots. The app reports a clear error on older SQLite versions rather than making a potentially inconsistent copy.
