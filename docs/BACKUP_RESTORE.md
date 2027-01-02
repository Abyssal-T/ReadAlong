# Full ReadAlong backup and restore

The Settings screen offers a **Full ReadAlong backup** of the reader library and its app-managed data. Restore accepts both the current checksummed ZIP format and the older Shizuku extractor's `ReadAlong-data-backup.tar.gz` format.

## Included

- The ReadAlong Room database, captured with a SQLite `VACUUM INTO` snapshot.
- App-private files, including imported EPUBs, artwork, app-managed audiobook media, and DataStore preferences.
- A manifest with file sizes, database schema versions, and SHA-256 checksums.

## Intentionally excluded

- Encrypted cloud credentials and Android Keystore keys. These are device-bound and must be re-entered when restoring on another device.
- For legacy TAR.GZ imports, all `shared_prefs/` files are intentionally skipped because they may contain ciphertext tied to the old device's Keystore. Current DataStore settings under `files/` are retained.
- Debug/crash logs.
- Audio or documents referenced from outside ReadAlong's private app storage. Re-select those files after restoring if their original location is unavailable.

## Safety

1. Export snapshots each database and hashes the exact bytes written to the archive.
2. Restore first stages the archive, rejects path traversal, links, duplicate entries, and oversized data, verifies every ZIP checksum, and runs SQLite integrity/schema-version checks. Legacy TAR imports validate header checksums, safely checkpoint any SQLite WAL/journal sidecars, and then create the same staged restore manifest.
3. The confirmation screen explains what is not included.
4. Restore restarts the app. The application applies the staged restore before opening the Room database.
5. Existing app files and database files are copied to a rollback snapshot before replacement. If restore is interrupted, startup attempts rollback before retrying.
6. Keep the original backup until the restored library opens and has been checked.

Manual full backups require SQLite 3.27 or newer for `VACUUM INTO` snapshots. The app reports a clear error on older SQLite versions rather than making a potentially inconsistent copy.
