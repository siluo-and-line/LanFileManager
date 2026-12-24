package com.siluo.lanfiles;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;

/**
 * 保活相关广播：
 *  - 看门狗（强力模式）：AlarmManager 每 5 分钟唤醒检查一次，若服务进程已被系统回收则自动重新拉起；
 *  - BOOT_COMPLETED / 应用更新：按设置“开机自启”或强力模式 + 上次处于运行状态时自动恢复服务。
 */
public final class KeepAliveReceiver extends BroadcastReceiver {

    public static final String ACTION_WATCHDOG = "com.siluo.lanfiles.action.WATCHDOG";
    private static final long WATCH_INTERVAL_MS = 5 * 60_000L;
    private static final int REQ_WATCHDOG = 3001;

    @Override
    public void onReceive(Context context, Intent intent) {
        Context app = context.getApplicationContext();
        String action = intent == null || intent.getAction() == null ? "" : intent.getAction();
        SharedPreferences sp = app.getSharedPreferences(FileServerService.PREFS, Context.MODE_PRIVATE);
        String mode = sp.getString(FileServerService.KEY_KEEP_MODE, FileServerService.KEEP_SMART);

        if (ACTION_WATCHDOG.equals(action)) {
            if (!FileServerService.KEEP_AGGRESSIVE.equals(mode)) {
                return;
            }
            boolean wantRun = sp.getBoolean(FileServerService.KEY_WANT_RUNNING, false);
            if (wantRun && !FileServerService.serviceAlive) {
                try {
                    Intent start = new Intent(app, FileServerService.class).setAction(FileServerService.ACTION_START);
                    if (Build.VERSION.SDK_INT >= 26) {
                        app.startForegroundService(start);
                    } else {
                        app.startService(start);
                    }
                } catch (Exception ignored) {
                    // 后台启动受限时等下一次看门狗再试
                }
            }
            schedule(app);
            return;
        }

        if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            boolean boot = sp.getBoolean(FileServerService.KEY_BOOT_START, false);
            boolean wantRun = sp.getBoolean(FileServerService.KEY_WANT_RUNNING, false);
            boolean aggressive = FileServerService.KEEP_AGGRESSIVE.equals(mode);
            if (Intent.ACTION_BOOT_COMPLETED.equals(action) && boot
                    || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action) && wantRun
                    || aggressive && wantRun) {
                // 开机 / 更新后用户尚未解锁时直接起前台服务可能被拒，忽略失败（看门狗会再拉）
                try {
                    Intent start = new Intent(app, FileServerService.class).setAction(FileServerService.ACTION_START);
                    if (Build.VERSION.SDK_INT >= 26) {
                        app.startForegroundService(start);
                    } else {
                        app.startService(start);
                    }
                } catch (Exception ignored) {
                }
            }
            if (aggressive && (wantRun || boot)) {
                schedule(app);
            }
        }
    }

    /** 安排下一次看门狗唤醒（允许在 Doze 休眠中触发，无需精确闹钟权限）。 */
    static void schedule(Context context) {
        try {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am == null) {
                return;
            }
            PendingIntent pi = watchdogIntent(context);
            if (Build.VERSION.SDK_INT >= 23) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + WATCH_INTERVAL_MS, pi);
            } else {
                am.set(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + WATCH_INTERVAL_MS, pi);
            }
        } catch (Exception ignored) {
        }
    }

    static void cancel(Context context) {
        try {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                am.cancel(watchdogIntent(context));
            }
        } catch (Exception ignored) {
        }
    }

    private static PendingIntent watchdogIntent(Context context) {
        Intent i = new Intent(context, KeepAliveReceiver.class).setAction(ACTION_WATCHDOG);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(context, REQ_WATCHDOG, i, flags);
    }
}