package com.bnovel.reader;

import android.accounts.Account;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import com.google.android.gms.auth.GoogleAuthException;
import com.google.android.gms.auth.GoogleAuthUtil;
import com.google.android.gms.auth.UserRecoverableAuthException;
import com.google.android.gms.auth.api.signin.GoogleSignIn;
import com.google.android.gms.auth.api.signin.GoogleSignInAccount;
import com.google.android.gms.auth.api.signin.GoogleSignInClient;
import com.google.android.gms.auth.api.signin.GoogleSignInOptions;
import com.google.android.gms.common.api.Scope;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

// Quản lý đăng nhập Google Drive, tạo thư mục "B-novel Backup", sao lưu / khôi phục dữ liệu
// và lên lịch tự động sao lưu mỗi ngày lúc 00:00.
final class DriveBackup {
    private DriveBackup() {}

    static final String ACTION_AUTO_BACKUP = "com.bnovel.reader.DRIVE_AUTO_BACKUP";
    static final String SCOPE_DRIVE_FILE = "https://www.googleapis.com/auth/drive.file";
    static final String OAUTH_SCOPE = "oauth2:" + SCOPE_DRIVE_FILE;
    static final String FOLDER_NAME = "B-novel Backup";
    static final String FILE_NAME = "bnovel-backup.json";

    private static final String PREFS = "bnovel_drive";
    private static final String KEY_EMAIL = "email";
    private static final String KEY_NAME = "name";
    private static final String KEY_FOLDER_ID = "folder_id";
    private static final String KEY_AUTO = "auto_0h";
    private static final String KEY_LAST_TS = "last_ts";
    private static final String KEY_LAST_DAY = "last_day";
    private static final String KEY_LAST_ERR = "last_err";
    private static final String SNAPSHOT_FILE = "backup_latest.json";
    private static final int ALARM_REQ = 4100;

    static final class Result {
        boolean ok;
        boolean notFound;
        String json;
        String modifiedTime;
        String msg;
        long ts;
        Intent recoveryIntent;
    }

    private static final class HttpRes {
        int code;
        String body;
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static GoogleSignInClient getSignInClient(Context ctx) {
        GoogleSignInOptions gso = new GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
            .requestScopes(new Scope(SCOPE_DRIVE_FILE))
            .build();
        return GoogleSignIn.getClient(ctx, gso);
    }

    static String getEmail(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String email = p.getString(KEY_EMAIL, "");
        if (email != null && !email.isEmpty()) return email;
        GoogleSignInAccount acc = GoogleSignIn.getLastSignedInAccount(ctx);
        if (acc != null && acc.getEmail() != null) {
            saveAccount(ctx, acc.getEmail(), acc.getDisplayName() != null ? acc.getDisplayName() : acc.getEmail());
            return acc.getEmail();
        }
        return "";
    }

    static boolean isSignedIn(Context ctx) {
        return !getEmail(ctx).isEmpty();
    }

    static boolean isAutoEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_AUTO, false);
    }

    static void saveAccount(Context ctx, String email, String name) {
        prefs(ctx).edit()
            .putString(KEY_EMAIL, email == null ? "" : email)
            .putString(KEY_NAME, name == null ? "" : name)
            .putString(KEY_LAST_ERR, "")
            .apply();
    }

    static void clearAccount(Context ctx) {
        cancelMidnight(ctx);
        prefs(ctx).edit()
            .remove(KEY_EMAIL)
            .remove(KEY_NAME)
            .remove(KEY_FOLDER_ID)
            .putBoolean(KEY_AUTO, false)
            .remove(KEY_LAST_ERR)
            .apply();
    }

    static String todayKey() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    static String getStatusJson(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            String email = getEmail(ctx);
            SharedPreferences p = prefs(ctx);
            o.put("signedIn", !email.isEmpty());
            o.put("email", email);
            o.put("name", p.getString(KEY_NAME, ""));
            o.put("auto", p.getBoolean(KEY_AUTO, false));
            o.put("lastTs", p.getLong(KEY_LAST_TS, 0L));
            o.put("lastDay", p.getString(KEY_LAST_DAY, ""));
            o.put("lastErr", p.getString(KEY_LAST_ERR, ""));
            o.put("folderName", FOLDER_NAME);
        } catch (Exception ignored) {}
        return o.toString();
    }

    static void saveSnapshot(Context ctx, String json) {
        if (json == null || json.isEmpty()) return;
        try {
            File f = new File(ctx.getApplicationContext().getFilesDir(), SNAPSHOT_FILE);
            DlCore.writeAtomic(f, json);
        } catch (Exception ignored) {}
    }

    static String readSnapshot(Context ctx) {
        File f = new File(ctx.getApplicationContext().getFilesDir(), SNAPSHOT_FILE);
        if (!f.isFile()) return "";
        try (FileInputStream in = new FileInputStream(f)) {
            return new String(DlCore.readAll(in), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    static void setAutoBackup(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_AUTO, enabled).apply();
        if (enabled && isSignedIn(ctx)) scheduleNextMidnight(ctx);
        else cancelMidnight(ctx);
    }

    private static PendingIntent alarmIntent(Context ctx) {
        Intent i = new Intent(ctx.getApplicationContext(), DriveBackupReceiver.class)
            .setAction(ACTION_AUTO_BACKUP);
        return PendingIntent.getBroadcast(
            ctx.getApplicationContext(),
            ALARM_REQ,
            i,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    static void scheduleNextMidnight(Context ctx) {
        try {
            AlarmManager am = (AlarmManager) ctx.getApplicationContext().getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Calendar cal = Calendar.getInstance();
            cal.set(Calendar.HOUR_OF_DAY, 0);
            cal.set(Calendar.MINUTE, 0);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);
            cal.add(Calendar.DAY_OF_YEAR, 1);
            long triggerAt = cal.getTimeInMillis();
            PendingIntent pi = alarmIntent(ctx);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (am.canScheduleExactAlarms()) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
                }
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            }
        } catch (Exception ignored) {}
    }

    static void cancelMidnight(Context ctx) {
        try {
            AlarmManager am = (AlarmManager) ctx.getApplicationContext().getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.cancel(alarmIntent(ctx));
        } catch (Exception ignored) {}
    }

    // ---------- Google Drive REST API v3 ----------
    private static String fetchToken(Context ctx, String email) throws IOException, GoogleAuthException {
        Account account = new Account(email, "com.google");
        return GoogleAuthUtil.getToken(ctx.getApplicationContext(), account, OAUTH_SCOPE);
    }

    private static HttpRes http(String method, String url, String token, String contentType, byte[] body, String overrideMethod) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(20000);
            c.setReadTimeout(30000);
            c.setRequestMethod(method);
            c.setRequestProperty("Authorization", "Bearer " + token);
            if (overrideMethod != null) c.setRequestProperty("X-HTTP-Method-Override", overrideMethod);
            if (contentType != null) c.setRequestProperty("Content-Type", contentType);
            if (body != null) {
                c.setDoOutput(true);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(body);
                    os.flush();
                }
            }
            HttpRes r = new HttpRes();
            r.code = c.getResponseCode();
            InputStream is = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (is != null) {
                try (InputStream in = is) {
                    r.body = new String(DlCore.readAll(in), StandardCharsets.UTF_8);
                }
            } else {
                r.body = "";
            }
            return r;
        } finally {
            c.disconnect();
        }
    }

    private static String findFolderId(Context ctx, String token) throws Exception {
        SharedPreferences p = prefs(ctx);
        String cached = p.getString(KEY_FOLDER_ID, "");
        if (cached != null && !cached.isEmpty()) {
            HttpRes check = http("GET", "https://www.googleapis.com/drive/v3/files/" + cached + "?fields=id,trashed", token, null, null, null);
            if (check.code == 401) throw new UnauthorizedException();
            if (check.code == 200) {
                JSONObject o = new JSONObject(check.body);
                if (!o.optBoolean("trashed", false) && cached.equals(o.optString("id"))) return cached;
            }
            p.edit().remove(KEY_FOLDER_ID).apply();
        }
        String q = "name='" + FOLDER_NAME + "' and mimeType='application/vnd.google-apps.folder' and trashed=false";
        String url = "https://www.googleapis.com/drive/v3/files?q=" + URLEncoder.encode(q, "UTF-8") + "&fields=files(id,name)&spaces=drive";
        HttpRes r = http("GET", url, token, null, null, null);
        if (r.code == 401) throw new UnauthorizedException();
        if (r.code < 200 || r.code >= 300) throw new IOException("Drive lỗi tìm thư mục (HTTP " + r.code + ")");
        JSONArray files = new JSONObject(r.body).optJSONArray("files");
        if (files != null && files.length() > 0) {
            String id = files.getJSONObject(0).getString("id");
            p.edit().putString(KEY_FOLDER_ID, id).apply();
            return id;
        }
        return null;
    }

    private static String findOrCreateFolder(Context ctx, String token) throws Exception {
        String id = findFolderId(ctx, token);
        if (id != null) return id;
        JSONObject meta = new JSONObject();
        meta.put("name", FOLDER_NAME);
        meta.put("mimeType", "application/vnd.google-apps.folder");
        HttpRes r = http("POST", "https://www.googleapis.com/drive/v3/files?fields=id", token,
            "application/json; charset=UTF-8", meta.toString().getBytes(StandardCharsets.UTF_8), null);
        if (r.code == 401) throw new UnauthorizedException();
        if (r.code < 200 || r.code >= 300) throw new IOException("Drive lỗi tạo thư mục (HTTP " + r.code + ")");
        id = new JSONObject(r.body).getString("id");
        prefs(ctx).edit().putString(KEY_FOLDER_ID, id).apply();
        return id;
    }

    private static JSONObject findBackupFile(String token, String folderId) throws Exception {
        String q = "name='" + FILE_NAME + "' and '" + folderId + "' in parents and trashed=false";
        String url = "https://www.googleapis.com/drive/v3/files?q=" + URLEncoder.encode(q, "UTF-8")
            + "&fields=files(id,name,modifiedTime)&orderBy=modifiedTime%20desc&spaces=drive";
        HttpRes r = http("GET", url, token, null, null, null);
        if (r.code == 401) throw new UnauthorizedException();
        if (r.code < 200 || r.code >= 300) throw new IOException("Drive lỗi tìm file (HTTP " + r.code + ")");
        JSONArray files = new JSONObject(r.body).optJSONArray("files");
        if (files != null && files.length() > 0) return files.getJSONObject(0);
        return null;
    }

    static Result uploadBackup(Context ctx, String json) {
        Result res = new Result();
        String email = getEmail(ctx);
        if (email.isEmpty()) {
            res.msg = "Chưa đăng nhập Google Drive";
            return res;
        }
        if (json == null || json.isEmpty()) {
            res.msg = "Không có dữ liệu sao lưu";
            return res;
        }
        saveSnapshot(ctx, json);
        for (int attempt = 0; attempt < 2; attempt++) {
            String token = null;
            try {
                token = fetchToken(ctx, email);
                String folderId = findOrCreateFolder(ctx, token);
                JSONObject existing = findBackupFile(token, folderId);
                byte[] data = json.getBytes(StandardCharsets.UTF_8);
                HttpRes up;
                if (existing != null) {
                    String fid = existing.getString("id");
                    String url = "https://www.googleapis.com/upload/drive/v3/files/" + fid + "?uploadType=media&fields=id,modifiedTime";
                    up = http("POST", url, token, "application/json; charset=UTF-8", data, "PATCH");
                } else {
                    String boundary = "bnovel_bk_" + System.currentTimeMillis();
                    JSONObject meta = new JSONObject();
                    meta.put("name", FILE_NAME);
                    meta.put("parents", new JSONArray().put(folderId));
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    bo.write(("--" + boundary + "\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                    bo.write(meta.toString().getBytes(StandardCharsets.UTF_8));
                    bo.write(("\r\n--" + boundary + "\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                    bo.write(data);
                    bo.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
                    String url = "https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,modifiedTime";
                    up = http("POST", url, token, "multipart/related; boundary=" + boundary, bo.toByteArray(), null);
                }
                if (up.code == 401) throw new UnauthorizedException();
                if (up.code < 200 || up.code >= 300) throw new IOException("Tải lên Drive lỗi (HTTP " + up.code + ")");
                long now = System.currentTimeMillis();
                prefs(ctx).edit()
                    .putLong(KEY_LAST_TS, now)
                    .putString(KEY_LAST_DAY, todayKey())
                    .putString(KEY_LAST_ERR, "")
                    .apply();
                res.ok = true;
                res.ts = now;
                res.msg = "Đã sao lưu lên Google Drive (" + FOLDER_NAME + ")";
                return res;
            } catch (UnauthorizedException u) {
                if (token != null) {
                    try { GoogleAuthUtil.clearToken(ctx.getApplicationContext(), token); } catch (Exception ignored) {}
                }
                if (attempt == 1) {
                    res.msg = "Phiên Google Drive hết hạn, vui lòng đăng nhập lại";
                    prefs(ctx).edit().putString(KEY_LAST_ERR, res.msg).apply();
                }
            } catch (UserRecoverableAuthException e) {
                res.recoveryIntent = e.getIntent();
                res.msg = "Cần cấp lại quyền truy cập Google Drive";
                prefs(ctx).edit().putString(KEY_LAST_ERR, res.msg).apply();
                return res;
            } catch (Exception e) {
                res.msg = e.getMessage() != null ? e.getMessage() : "Sao lưu thất bại";
                prefs(ctx).edit().putString(KEY_LAST_ERR, res.msg).apply();
                return res;
            }
        }
        return res;
    }

    static Result downloadBackup(Context ctx) {
        Result res = new Result();
        String email = getEmail(ctx);
        if (email.isEmpty()) {
            res.msg = "Chưa đăng nhập Google Drive";
            return res;
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            String token = null;
            try {
                token = fetchToken(ctx, email);
                String folderId = findFolderId(ctx, token);
                if (folderId == null) {
                    res.notFound = true;
                    res.msg = "Chưa có thư mục " + FOLDER_NAME + " trên Google Drive";
                    return res;
                }
                JSONObject existing = findBackupFile(token, folderId);
                if (existing == null) {
                    res.notFound = true;
                    res.msg = "Chưa có bản sao lưu nào trong " + FOLDER_NAME;
                    return res;
                }
                String fid = existing.getString("id");
                HttpRes dl = http("GET", "https://www.googleapis.com/drive/v3/files/" + fid + "?alt=media", token, null, null, null);
                if (dl.code == 401) throw new UnauthorizedException();
                if (dl.code < 200 || dl.code >= 300) throw new IOException("Tải từ Drive lỗi (HTTP " + dl.code + ")");
                res.ok = true;
                res.json = dl.body;
                res.modifiedTime = existing.optString("modifiedTime", "");
                return res;
            } catch (UnauthorizedException u) {
                if (token != null) {
                    try { GoogleAuthUtil.clearToken(ctx.getApplicationContext(), token); } catch (Exception ignored) {}
                }
                if (attempt == 1) res.msg = "Phiên Google Drive hết hạn, vui lòng đăng nhập lại";
            } catch (UserRecoverableAuthException e) {
                res.recoveryIntent = e.getIntent();
                res.msg = "Cần cấp lại quyền truy cập Google Drive";
                return res;
            } catch (Exception e) {
                res.msg = e.getMessage() != null ? e.getMessage() : "Khôi phục thất bại";
                return res;
            }
        }
        return res;
    }

    private static final class UnauthorizedException extends Exception {}
}
