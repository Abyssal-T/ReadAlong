package com.example.readalongbackup;
import android.os.ParcelFileDescriptor;
interface IBackupService {
    String checkTargetAccess();
    ParcelFileDescriptor createBackup();
}
