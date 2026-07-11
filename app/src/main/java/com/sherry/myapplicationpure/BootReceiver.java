package com.sherry.myapplicationpure;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;

import androidx.core.content.ContextCompat;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class BootReceiver extends BroadcastReceiver {

    private static final String ACTION_BOOT_RETRY_AUTO_START = "com.sherry.myapplicationpure.action.BOOT_RETRY_AUTO_START";
    private static final String ACTION_USER_UNLOCKED = "android.intent.action.USER_UNLOCKED";
    private static final String ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON";
    private static final String ACTION_HTC_QUICKBOOT_POWERON = "com.htc.intent.action.QUICKBOOT_POWERON";
    private static final String EXTRA_RETRY_ATTEMPT = "retry_attempt";
    private static final int REQUEST_CODE_BOOT_RETRY_BASE = 31000;
    private static final int REQUEST_CODE_ACTIVITY_RECOVERY_BASE = 32000;
    private static final long[] RETRY_DELAYS_MS = new long[]{15_000L, 60_000L, 180_000L};
    private static final long[] ACTIVITY_RECOVERY_DELAYS_MS = new long[]{2_000L, 30_000L, 90_000L};

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;

        String action = intent.getAction();
        boolean shouldStart = isAutoStartAction(action);
        if (!shouldStart) return;

        int attempt = intent.getIntExtra(EXTRA_RETRY_ATTEMPT, 0);
        try {
            boolean autoStartEnabled = context
                .getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(MainActivity.KEY_SERVICE_AUTO_START, false);
            if (!autoStartEnabled) {
                appendBootLog(context, "跳过自启动: 开机自启未开启 action=" + action + ", attempt=" + attempt);
                return;
            }

            File configFile = new File(context.getFilesDir(), "config.json");
            if (!configFile.exists()) {
                appendBootLog(context, "跳过自启动: config.json 不存在 action=" + action + ", attempt=" + attempt);
                scheduleRetryIfNeeded(context, attempt + 1, "config_missing");
                return;
            }

            JSONObject root = readJson(configFile);
            JSONObject gateway = root.optJSONObject("gateway");
            JSONObject bemfa = root.optJSONObject("bemfa");
            if (gateway == null || bemfa == null) {
                appendBootLog(context, "跳过自启动: 配置缺少 gateway/bemfa action=" + action + ", attempt=" + attempt);
                return;
            }

            String ip = gateway.optString("ip", "").trim();
            String key = bemfa.optString("key", "").trim();
            if (ip.isEmpty() || key.isEmpty()) {
                appendBootLog(context, "跳过自启动: 网关IP或Bemfa Key为空 action=" + action + ", attempt=" + attempt);
                return;
            }

            markBridgeDisconnected(context, "boot_autostart_" + action + "_attempt_" + attempt);
            boolean started = startBridgeService(context, ip, key, action, attempt);
            if (started) {
                appendBootLog(context, "已发送自启动服务请求 action=" + action + ", attempt=" + attempt
                    + ", gateway_ip=" + ip + ", key_len=" + key.length());
                scheduleActivityRecoveryIfNeeded(context, attempt, "service_start_sent");
                scheduleRetryIfNeeded(context, attempt + 1, "post_start_check");
            } else {
                scheduleActivityRecoveryIfNeeded(context, attempt, "service_start_failed");
                scheduleRetryIfNeeded(context, attempt + 1, "start_failed");
            }
        } catch (Exception e) {
            appendBootLog(context, "自启动异常 action=" + action + ", attempt=" + attempt + ", error=" + e.getMessage());
            scheduleActivityRecoveryIfNeeded(context, attempt, "receiver_exception");
            scheduleRetryIfNeeded(context, attempt + 1, "exception");
        }
    }

    private boolean isAutoStartAction(String action) {
        return Intent.ACTION_BOOT_COMPLETED.equals(action)
            || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)
            || ACTION_USER_UNLOCKED.equals(action)
            || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
            || ACTION_QUICKBOOT_POWERON.equals(action)
            || ACTION_HTC_QUICKBOOT_POWERON.equals(action)
            || ACTION_BOOT_RETRY_AUTO_START.equals(action);
    }

    private boolean startBridgeService(Context context, String ip, String key, String action, int attempt) {
        try {
            Intent serviceIntent = new Intent(context, PythonRunnerService.class);
            serviceIntent.setAction(PythonRunnerService.ACTION_START_AUTO);
            serviceIntent.putExtra(PythonRunnerService.EXTRA_GATEWAY_IP, ip);
            serviceIntent.putExtra(PythonRunnerService.EXTRA_BEMFA_KEY, key);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(context, serviceIntent);
            } else {
                context.startService(serviceIntent);
            }
            return true;
        } catch (Exception e) {
            appendBootLog(context, "发送自启动服务请求失败 action=" + action + ", attempt=" + attempt + ", error=" + e.getMessage());
            return false;
        }
    }

    private void scheduleRetryIfNeeded(Context context, int nextAttempt, String reason) {
        if (nextAttempt <= 0 || nextAttempt > RETRY_DELAYS_MS.length) return;
        try {
            long delayMs = RETRY_DELAYS_MS[nextAttempt - 1];
            Intent retryIntent = new Intent(context, BootReceiver.class);
            retryIntent.setAction(ACTION_BOOT_RETRY_AUTO_START);
            retryIntent.putExtra(EXTRA_RETRY_ATTEMPT, nextAttempt);

            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pendingIntent = PendingIntent.getBroadcast(
                context,
                REQUEST_CODE_BOOT_RETRY_BASE + nextAttempt,
                retryIntent,
                flags
            );

            AlarmManager alarmManager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (alarmManager == null) return;
            long triggerAtMs = SystemClock.elapsedRealtime() + delayMs;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMs, pendingIntent);
            } else {
                alarmManager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMs, pendingIntent);
            }
            appendBootLog(context, "已安排自启动重试 attempt=" + nextAttempt + ", delay_ms=" + delayMs + ", reason=" + reason);
        } catch (Exception e) {
            appendBootLog(context, "安排自启动重试失败 attempt=" + nextAttempt + ", reason=" + reason + ", error=" + e.getMessage());
        }
    }

    private void scheduleActivityRecoveryIfNeeded(Context context, int attempt, String reason) {
        int index = Math.max(0, Math.min(attempt, ACTIVITY_RECOVERY_DELAYS_MS.length - 1));
        try {
            long delayMs = ACTIVITY_RECOVERY_DELAYS_MS[index];
            String recoveryReason = reason + "_attempt_" + attempt;
            markForegroundRecoveryPending(context, recoveryReason);
            Intent activityIntent = new Intent(context, BootRecoveryActivity.class);
            activityIntent.putExtra(BootRecoveryActivity.EXTRA_REASON, recoveryReason);
            activityIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);

            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pendingIntent = PendingIntent.getActivity(
                context,
                REQUEST_CODE_ACTIVITY_RECOVERY_BASE + index,
                activityIntent,
                flags
            );

            AlarmManager alarmManager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (alarmManager == null) return;
            long triggerAtMs = SystemClock.elapsedRealtime() + delayMs;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMs, pendingIntent);
            } else {
                alarmManager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMs, pendingIntent);
            }
            appendBootLog(context, "已安排Activity兜底启动 attempt=" + attempt + ", delay_ms=" + delayMs + ", reason=" + reason);
        } catch (Exception e) {
            appendBootLog(context, "安排Activity兜底失败 attempt=" + attempt + ", reason=" + reason + ", error=" + e.getMessage());
        }
    }

    private void markForegroundRecoveryPending(Context context, String reason) {
        try {
            context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(MainActivity.KEY_BOOT_FOREGROUND_PENDING, true)
                .putString(MainActivity.KEY_BOOT_FOREGROUND_PENDING_REASON, reason)
                .putLong(MainActivity.KEY_BOOT_FOREGROUND_PENDING_WALL_MS, System.currentTimeMillis())
                .apply();
        } catch (Exception ignored) {
        }
    }

    private void markBridgeDisconnected(Context context, String reason) {
        try {
            File statusFile = new File(context.getFilesDir(), "bridge_status.json");
            JSONObject root = new JSONObject();
            root.put("connected", false);
            root.put("updated_at", System.currentTimeMillis() / 1000L);
            root.put("reason", reason);
            try (FileOutputStream fos = new FileOutputStream(statusFile, false)) {
                fos.write(root.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
    }

    private void appendBootLog(Context context, String msg) {
        try {
            File logFile = new File(context.getFilesDir(), "sys.log");
            String time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(new Date());
            String line = time + " [BOOT] " + msg + "\n";
            try (FileOutputStream fos = new FileOutputStream(logFile, true)) {
                fos.write(line.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
    }

    private JSONObject readJson(File file) throws Exception {
        try (FileInputStream fis = new FileInputStream(file)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int len;
            while ((len = fis.read(buffer)) != -1) {
                baos.write(buffer, 0, len);
            }
            return new JSONObject(new String(baos.toByteArray(), StandardCharsets.UTF_8));
        }
    }
}
