package com.bnovel.reader;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;

// Nhận lịch hẹn lúc 00:00 mỗi ngày (và sau khi khởi động lại máy) để tự động sao lưu lên Google Drive.
public class DriveBackupReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(final Context context, Intent intent) {
        if (intent == null) return;
        String act = intent.getAction();
        final Context appCtx = context.getApplicationContext();

        if (Intent.ACTION_BOOT_COMPLETED.equals(act) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(act)) {
            if (DriveBackup.isAutoEnabled(appCtx) && DriveBackup.isSignedIn(appCtx)) {
                DriveBackup.scheduleNextMidnight(appCtx);
            }
            return;
        }

        if (!DriveBackup.ACTION_AUTO_BACKUP.equals(act)) return;
        if (!DriveBackup.isAutoEnabled(appCtx) || !DriveBackup.isSignedIn(appCtx)) return;

        // Lên lịch luôn cho 00:00 ngày hôm sau
        DriveBackup.scheduleNextMidnight(appCtx);

        final PendingResult pr = goAsync();
        new Thread(() -> {
            PowerManager.WakeLock wl = null;
            try {
                PowerManager pm = (PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bnovel:drive_auto_bk");
                    wl.acquire(60_000L);
                }
                String json = DriveBackup.readSnapshot(appCtx);
                if (json != null && !json.isEmpty()) {
                    DriveBackup.uploadBackup(appCtx, json);
                    MainActivity a = MainActivity.instance;
                    if (a != null) a.driveNotifyStatus();
                }
            } catch (Exception ignored) {
            } finally {
                if (wl != null && wl.isHeld()) {
                    try { wl.release(); } catch (Exception ignored) {}
                }
                try { pr.finish(); } catch (Exception ignored) {}
            }
        }, "drive-auto-bk").start();
    }
}
