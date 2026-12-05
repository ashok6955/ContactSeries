package com.nityam.contactseries;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class OneDriveManager {
    private static final String PREFS = "onedrive_prefs";
    private static final String KEY_CLIENT_ID = "client_id";
    private static final String KEY_ACCESS_TOKEN = "access_token";
    private static final String KEY_REFRESH_TOKEN = "refresh_token";
    private static final String KEY_EXPIRES_AT = "expires_at";
    private static final String KEY_VERIFIER = "pkce_verifier";
    private static final String LOGS_FILE = "onedrive_logs.json";

    private static final String DEFAULT_CLIENT_ID = "2566d359-add1-44a8-a860-20cd28ae48de";
    public static final String REDIRECT_URI = "contactseries://auth";
    private static final String AUTH_URL = "https://login.microsoftonline.com/consumers/oauth2/v2.0/authorize";
    private static final String TOKEN_URL = "https://login.microsoftonline.com/consumers/oauth2/v2.0/token";

    private static String getDeviceBackupUrl() {
        String model = android.os.Build.MODEL == null ? "Phone" : android.os.Build.MODEL.replaceAll("[^a-zA-Z0-9_-]", "_");
        return "https://graph.microsoft.com/v1.0/me/drive/root:/ContactSeries_Backup/Backup_" + model + ".json:/content";
    }

    private static String getDeviceSnapshotUrl() {
        String model = android.os.Build.MODEL == null ? "Phone" : android.os.Build.MODEL.replaceAll("[^a-zA-Z0-9_-]", "_");
        return "https://graph.microsoft.com/v1.0/me/drive/root:/ContactSeries_Backup/Full_Snapshot_" + model + ".json:/content";
    }

    public void uploadFullSnapshot(byte[] jsonBytes, int totalContacts) throws Exception {
        String token = getValidAccessToken();
        HttpURLConnection conn = (HttpURLConnection) new URL(getDeviceSnapshotUrl()).openConnection();
        conn.setRequestMethod("PUT");
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        conn.setDoOutput(true);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(jsonBytes);
        }
        int code = conn.getResponseCode();
        conn.disconnect();
        if (code < 200 || code >= 300) {
            throw new RuntimeException("Snapshot HTTP " + code);
        }
        String ts = new SimpleDateFormat("dd/MM/yyyy hh:mm:ss a", Locale.getDefault()).format(new Date());
        String model = android.os.Build.MODEL == null ? "Phone" : android.os.Build.MODEL.replaceAll("[^a-zA-Z0-9_-]", "_");
        appendLog("📅 " + ts + "\n📸 पूरा फोन बैकअप: " + totalContacts + " कॉन्टैक्ट्स\n📁 ContactSeries_Backup/Full_Snapshot_" + model + ".json");
    }

    private final Context context;
    private final SharedPreferences prefs;

    public OneDriveManager(Context context) {
        this.context = context.getApplicationContext();
        this.prefs = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public String getClientId() {
        String saved = prefs.getString(KEY_CLIENT_ID, "");
        return saved.isEmpty() ? DEFAULT_CLIENT_ID : saved;
    }

    public void setClientId(String clientId) {
        prefs.edit().putString(KEY_CLIENT_ID, clientId == null ? "" : clientId.trim()).apply();
    }

    public boolean isConnected() {
        return !prefs.getString(KEY_REFRESH_TOKEN, "").isEmpty()
                || !prefs.getString(KEY_ACCESS_TOKEN, "").isEmpty();
    }

    public String buildAuthUrl(String clientId) throws Exception {
        String cid = (clientId == null || clientId.trim().isEmpty()) ? getClientId() : clientId.trim();
        if (cid.isEmpty()) {
            throw new IllegalArgumentException("पहले Microsoft App Client ID डालें");
        }
        setClientId(cid);

        byte[] randomBytes = new byte[32];
        new SecureRandom().nextBytes(randomBytes);
        String verifier = Base64.encodeToString(randomBytes, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        prefs.edit().putString(KEY_VERIFIER, verifier).apply();

        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(verifier.getBytes(StandardCharsets.US_ASCII));
        String challenge = Base64.encodeToString(digest, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);

        return AUTH_URL
                + "?client_id=" + URLEncoder.encode(cid, "UTF-8")
                + "&response_type=code"
                + "&redirect_uri=" + URLEncoder.encode(REDIRECT_URI, "UTF-8")
                + "&response_mode=query"
                + "&scope=" + URLEncoder.encode("Files.ReadWrite offline_access", "UTF-8")
                + "&code_challenge=" + URLEncoder.encode(challenge, "UTF-8")
                + "&code_challenge_method=S256";
    }

    public void startBrowserLogin(Context activityContext, String clientId) throws Exception {
        String url = buildAuthUrl(clientId);
        Intent browserIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        activityContext.startActivity(browserIntent);
    }

    public void handleAuthRedirect(Uri uri) throws Exception {
        if (uri == null) return;
        String error = uri.getQueryParameter("error_description");
        if (error != null) throw new RuntimeException(error);

        String code = uri.getQueryParameter("code");
        if (code == null || code.isEmpty()) {
            throw new RuntimeException("Authorization code नहीं मिला");
        }

        String cid = getClientId();
        String verifier = prefs.getString(KEY_VERIFIER, "");

        String body = "client_id=" + URLEncoder.encode(cid, "UTF-8")
                + "&scope=" + URLEncoder.encode("Files.ReadWrite offline_access", "UTF-8")
                + "&code=" + URLEncoder.encode(code, "UTF-8")
                + "&redirect_uri=" + URLEncoder.encode(REDIRECT_URI, "UTF-8")
                + "&grant_type=authorization_code"
                + "&code_verifier=" + URLEncoder.encode(verifier, "UTF-8");

        requestAndSaveToken(body);
    }

    private synchronized String getValidAccessToken() throws Exception {
        String token = prefs.getString(KEY_ACCESS_TOKEN, "");
        long expiresAt = prefs.getLong(KEY_EXPIRES_AT, 0);
        if (!token.isEmpty() && System.currentTimeMillis() < (expiresAt - 60_000)) {
            return token;
        }
        String refresh = prefs.getString(KEY_REFRESH_TOKEN, "");
        String cid = getClientId();
        if (refresh.isEmpty() || cid.isEmpty()) {
            throw new IllegalStateException("OneDrive जुड़ा नहीं है");
        }
        String body = "client_id=" + URLEncoder.encode(cid, "UTF-8")
                + "&scope=" + URLEncoder.encode("Files.ReadWrite offline_access", "UTF-8")
                + "&refresh_token=" + URLEncoder.encode(refresh, "UTF-8")
                + "&grant_type=refresh_token";
        requestAndSaveToken(body);
        return prefs.getString(KEY_ACCESS_TOKEN, "");
    }

    private void requestAndSaveToken(String formBody) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(TOKEN_URL).openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        conn.setDoOutput(true);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(formBody.getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        BufferedReader br = new BufferedReader(new InputStreamReader(
                code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream(),
                StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) sb.append(line);
        conn.disconnect();

        JSONObject json = new JSONObject(sb.toString());
        if (code < 200 || code >= 300) {
            throw new RuntimeException(json.optString("error_description", "Token error HTTP " + code));
        }
        String access = json.getString("access_token");
        String refresh = json.optString("refresh_token", prefs.getString(KEY_REFRESH_TOKEN, ""));
        long expiresIn = json.optLong("expires_in", 3600);
        prefs.edit()
                .putString(KEY_ACCESS_TOKEN, access)
                .putString(KEY_REFRESH_TOKEN, refresh)
                .putLong(KEY_EXPIRES_AT, System.currentTimeMillis() + expiresIn * 1000L)
                .apply();
    }

    public void uploadBackup(byte[] jsonBytes, int count) throws Exception {
        String token = getValidAccessToken();
        HttpURLConnection conn = (HttpURLConnection) new URL(getDeviceBackupUrl()).openConnection();
        conn.setRequestMethod("PUT");
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        conn.setDoOutput(true);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(jsonBytes);
        }
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            String errBody = "";
            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) errBody += line;
            } catch (Exception ignored) {
            }
            conn.disconnect();
            throw new RuntimeException("HTTP " + code + " " + errBody);
        }
        conn.disconnect();
        String ts = new SimpleDateFormat("dd/MM/yyyy hh:mm:ss a", Locale.getDefault()).format(new Date());
        String model = android.os.Build.MODEL == null ? "Phone" : android.os.Build.MODEL.replaceAll("[^a-zA-Z0-9_-]", "_");
        appendLog("📅 " + ts + "\n✅ " + count + " कॉन्टैक्ट्स अपलोड हुए\n📁 ContactSeries_Backup/Backup_" + model + ".json");
    }

    public void logError(String msg) {
        String ts = new SimpleDateFormat("dd/MM/yyyy hh:mm:ss a", Locale.getDefault()).format(new Date());
        appendLog("📅 " + ts + "\n❌ बैकअप फेल: " + (msg == null ? "Unknown" : msg));
    }

    public String downloadBackup() throws Exception {
        String token = getValidAccessToken();
        HttpURLConnection conn = (HttpURLConnection) new URL(getDeviceBackupUrl()).openConnection();
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Authorization", "Bearer " + token);
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            conn.disconnect();
            throw new RuntimeException("OneDrive Download HTTP " + code);
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        conn.disconnect();
        return sb.toString();
    }

    private synchronized void appendLog(String entry) {
        List<String> logs = loadLogs();
        logs.add(0, entry);
        if (logs.size() > 100) logs = logs.subList(0, 100);
        JSONArray arr = new JSONArray(logs);
        try (FileOutputStream fos = new FileOutputStream(new File(context.getFilesDir(), LOGS_FILE))) {
            fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    public synchronized List<String> loadLogs() {
        List<String> list = new ArrayList<>();
        File file = new File(context.getFilesDir(), LOGS_FILE);
        if (!file.exists()) return list;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            JSONArray arr = new JSONArray(sb.toString());
            for (int i = 0; i < arr.length(); i++) {
                list.add(arr.getString(i));
            }
        } catch (Exception ignored) {
        }
        return list;
    }
}
