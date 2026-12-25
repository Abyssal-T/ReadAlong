# Background audiobook generation recovery

ReadAlong keeps the canonical project, cast, chapter checkpoints, and completed artifacts on the phone. GitHub Actions performs the configured cloud processing.

## Recovery behavior

- A persistent WorkManager task checks for completed GitHub jobs when the app goes into the background and periodically thereafter.
- Remote polling is attempted only when the saved GitHub token, payload-encryption key, and validated internet connection are available.
- Completed chapter-analysis and M4B artifacts are downloaded, verified, and committed to app-private storage before their remote artifacts are removed.
- Job synchronization and artifact downloads are serialized with foreground UI operations.
- If a download is temporarily unavailable, WorkManager retries with exponential backoff. Invalid or expired artifacts are recorded as failures instead of retrying forever.
- When Cloud-first or Hybrid mode is selected and the local model has passed its on-device self-test, the worker reconciles up to two recovered chapter chunks per run. It also works without cloud credentials for already-downloaded chapter chunks.
- The chapter stores which chunk indexes have been compared, so a process interruption does not repeat completed comparisons. User review decisions are retained when a chunk is checked again.
- The worker avoids heavy work while the app is foregrounded. The chapter screen also provides a manual **Verify next chunk locally** action.

## Limits

- Android battery optimization, force-stop, storage pressure, and WorkManager scheduling can delay background work. The app performs another recovery pass when it next enters the background or is reopened.
- A cloud artifact that has expired before download cannot be recovered; the job is marked failed and must be rerun.
- Pending cloud payloads/results are encrypted with a device-bound Keystore key. If that key is lost during uninstall or migration, the artifact cannot be decrypted; the worker marks the job failed and the chapter/export must be submitted again.
- Local verification requires the downloaded model, sufficient RAM, and a self-test pass for the current app build.
