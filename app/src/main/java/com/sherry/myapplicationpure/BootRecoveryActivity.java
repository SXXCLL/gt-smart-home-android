package com.sherry.myapplicationpure;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class BootRecoveryActivity extends Activity {

    public static final String EXTRA_REASON = "reason";
    private static final long CONNECTED_STATUS_MAX_AGE_MS = 2 * 60_000L;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        tryStartBridge();
        finish();
        overridePendingTransition(0, 0);
    }

    private void tryStartBridge() {
        String reason = getIntent() == null ? "" : getIntent().getStringExtra(EXTRA_REASON);
        try {
            boolean autoStartEnabled = getSharedPreferences(MainActivity.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(MainActivity.KEY_SERVICE_AUTO_START, false);
            if (!autoStartEnabled) {
                appendBootLog("Activity兜底跳过: 开机自启未开启 reason=" + reason);
                return;
            }

            File configFile = new File(getFilesDir(), "config.json");
            if (!configFile.exists()) {
                appendBootLog("Activity兜底跳过: config.json 不存在 reason=" + reason);
                return;
            }

            JSONObject root = readJson(configFile);
            JSONObject gateway = root.optJSONObject("gateway");
            JSONObject bemfa = root.optJSONObject("bemfa");
            if (gateway == null || bemfa == null) {
                appendBootLog("Activity兜底跳过: 配置缺少 gateway/bemfa reason=" + reason);
                return;
            }

            String ip = gateway.optString("ip", "").trim();
            String key = bemfa.optString("key", "").trim();
            if (ip.isEmpty() || key.isEmpty()) {
                appendBootLog("Activity兜底跳过: 网关IP或Bemfa Key为空 reason=" + reason);
                return;
            }

            if (isBridgeConnected()) {
                appendBootLog("Activity兜底跳过: 云桥接已连接 reason=" + reason);
                return;
            }

            markForegroundRecoveryPending(reason);
            Intent activityIntent = new Intent(this, MainActivity.class);
            activityIntent.putExtra(MainActivity.EXTRA_BOOT_FOREGROUND_RECOVERY, true);
            activityIntent.putExtra(MainActivity.EXTRA_BOOT_FOREGROUND_REASON, reason);
            activityIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(activityIntent);
            appendBootLog("Activity兜底已拉起前台页面 reason=" + reason
                + ", gateway_ip=" + ip + ", key_len=" + key.length());
        } catch (Exception e) {
            appendBootLog("Activity兜底异常 reason=" + reason + ", error=" + e.getMessage());
        }
    }

    private void markForegroundRecoveryPending(String reason) {
        try {
            getSharedPreferences(MainActivity.PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putBoolean(MainActivity.KEY_BOOT_FOREGROUND_PENDING, true)
                .putString(MainActivity.KEY_BOOT_FOREGROUND_PENDING_REASON, reason)
                .putLong(MainActivity.KEY_BOOT_FOREGROUND_PENDING_WALL_MS, System.currentTimeMillis())
                .apply();
        } catch (Exception ignored) {
        }
    }

    private boolean isBridgeConnected() {
        try {
            File statusFile = new File(getFilesDir(), "bridge_status.json");
            if (!statusFile.exists()) return false;
            JSONObject root = readJson(statusFile);
            if (!root.optBoolean("connected", false)) return false;
            long updatedAtMs = root.optLong("updated_at", 0L) * 1000L;
            if (updatedAtMs <= 0L) return false;
            long ageMs = System.currentTimeMillis() - updatedAtMs;
            long currentBootWallMs = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime();
            boolean fresh = updatedAtMs >= currentBootWallMs - 2_000L && ageMs <= CONNECTED_STATUS_MAX_AGE_MS;
            if (!fresh) {
                appendBootLog("Activity兜底忽略过期云桥接状态 updated_at=" + updatedAtMs + ", age_ms=" + ageMs);
            }
            return fresh;
        } catch (Exception e) {
            return false;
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

    private void appendBootLog(String msg) {
        try {
            File logFile = new File(getFilesDir(), "sys.log");
            String time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(new Date());
            String line = time + " [BOOT] " + msg + "\n";
            try (FileOutputStream fos = new FileOutputStream(logFile, true)) {
                fos.write(line.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
    }
}
