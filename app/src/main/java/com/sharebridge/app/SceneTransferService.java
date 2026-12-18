/*
 * ShareBridge - Android local-network file transfer
 * Copyright (C) 2026 liufan-eats-code
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package com.sharebridge.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Foreground keep-alive for a Scene test session. Scene runs its data
 * plane in a root daemon, immune to app standby; ShareBridge runs in the
 * app process, so the scene section holds a foreground service (progress
 * notification), a partial WakeLock and a Wi-Fi low-latency lock for the
 * duration of the test, letting the user leave the screen mid-transfer.
 *
 * Every acquisition is best-effort: a missing permission degrades to a
 * note the UI shows ({@link #degradedNote()}), never a crash and never a
 * silent claim that a lock is held when it is not.
 */
public final class SceneTransferService extends Service {
    private static final String CHANNEL = "scene_test";
    private static final int NOTIF_ID = 47778;
    private static final String ACTION_STOP = "com.sharebridge.app.SCENE_STOP";
    private static final String EXTRA_TITLE = "title";
    private static final String EXTRA_TEXT = "text";
    private static final String EXTRA_PCT = "pct";

    private static volatile String degraded = "";
    private static volatile boolean running;

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    public static boolean isRunning() { return running; }

    /** Locks/permissions that could not be obtained, for honest UI copy. */
    public static String degradedNote() { return degraded; }

    /** Starts (or updates) the foreground notification + locks. */
    public static void start(Context ctx, String title, String text, int pct) {
        Intent i = new Intent(ctx, SceneTransferService.class);
        i.putExtra(EXTRA_TITLE, title);
        i.putExtra(EXTRA_TEXT, text);
        i.putExtra(EXTRA_PCT, pct);
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (Exception e) {
            degraded = appendNote(degraded,
                    "前台服务启动失败（" + e.getMessage() + "），息屏/后台可能降速");
            AppLog.w("scene", "前台服务启动失败: " + e.getMessage());
        }
    }

    public static void update(Context ctx, String title, String text, int pct) {
        if (!running) {
            start(ctx, title, text, pct);
            return;
        }
        Intent i = new Intent(ctx, SceneTransferService.class);
        i.putExtra(EXTRA_TITLE, title);
        i.putExtra(EXTRA_TEXT, text);
        i.putExtra(EXTRA_PCT, pct);
        try {
            ctx.startService(i);
        } catch (Exception ignored) { }
    }

    /** Stops the service and releases every lock. Safe to call twice. */
    public static void stop(Context ctx) {
        degraded = "";
        try {
            Intent i = new Intent(ctx, SceneTransferService.class);
            i.setAction(ACTION_STOP);
            ctx.startService(i);
        } catch (Exception ignored) { }
        try {
            ctx.stopService(new Intent(ctx, SceneTransferService.class));
        } catch (Exception ignored) { }
    }

    private static String appendNote(String base, String note) {
        if (base == null || base.isEmpty()) return note;
        if (base.contains(note)) return base;
        return base + "；" + note;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            releaseLocks();
            running = false;
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        String title = intent == null ? null : intent.getStringExtra(EXTRA_TITLE);
        String text = intent == null ? null : intent.getStringExtra(EXTRA_TEXT);
        int pct = intent == null ? -1 : intent.getIntExtra(EXTRA_PCT, -1);
        Notification n = buildNotification(
                title == null ? "Scene 测试传输中" : title,
                text == null ? "" : text, pct);
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                // Reflection keeps older runtimes away from the constant.
                int type = 1; // ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC (API 29+)
                try {
                    Class<?> info = Class.forName("android.content.pm.ServiceInfo");
                    type = info.getField("FOREGROUND_SERVICE_TYPE_DATA_SYNC").getInt(null);
                } catch (Exception ignored) { }
                startForeground(NOTIF_ID, n, type);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Exception e) {
            degraded = appendNote(degraded,
                    "前台通知启动失败（" + e.getMessage() + "），后台保活降级");
            AppLog.w("scene", "startForeground 失败: " + e.getMessage());
            try { startForeground(NOTIF_ID, n); } catch (Exception ignored) { }
        }
        running = true;
        acquireLocks();
        return START_STICKY;
    }

    @Override public void onDestroy() {
        releaseLocks();
        running = false;
        super.onDestroy();
    }

    private Notification buildNotification(String title, String text, int pct) {
        NotificationManager nm = (NotificationManager)
                getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL,
                    "Scene 测试传输", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Scene 测试传输进度");
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, piFlags);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true);
        if (pct >= 0) b.setProgress(100, Math.min(100, pct), false);
        else b.setProgress(0, 0, true);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            degraded = appendNote(degraded,
                    "未授予通知权限，前台服务通知不显示（保活本身仍生效）");
        }
        return b.build();
    }

    private void acquireLocks() {
        if (wakeLock == null) {
            try {
                PowerManager pm = (PowerManager)
                        getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                            "sharebridge:scene-test");
                    wakeLock.setReferenceCounted(false);
                    wakeLock.acquire(6L * 60 * 60 * 1000);
                }
            } catch (Exception e) {
                degraded = appendNote(degraded,
                        "WakeLock 获取失败（" + e.getMessage() + "），息屏可能降速");
            }
        }
        if (wifiLock == null) {
            try {
                WifiManager wm = (WifiManager) getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    int mode = Build.VERSION.SDK_INT >= 29
                            ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                            : WifiManager.WIFI_MODE_FULL;
                    wifiLock = wm.createWifiLock(mode, "sharebridge:scene-test");
                    wifiLock.setReferenceCounted(false);
                    wifiLock.acquire();
                }
            } catch (Exception e) {
                degraded = appendNote(degraded,
                        "Wi-Fi 低延迟锁获取失败（" + e.getMessage() + "）");
            }
        }
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) { }
        wakeLock = null;
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) { }
        wifiLock = null;
    }
}
