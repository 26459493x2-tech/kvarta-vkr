package ru.nikonov.klyuch;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** Local operations facade with optional HTTP transport for a future network version. */
final class Api {
    final SharedPreferences prefs;
    final OfflineStore local;
    Api(Context context) {
        prefs = context.getSharedPreferences("session", Context.MODE_PRIVATE);
        local=OfflineStore.get(context);
        if(!prefs.getBoolean("local_migration_v020",false))prefs.edit().putBoolean("local_migration_v020",true).putBoolean("use_remote",false).remove("token").remove("user").apply();
        String endpoint=BuildConfig.API_BASE_URL;
        if(!isLocal()&&!endpoint.isEmpty()&&!endpoint.equals(prefs.getString("build_endpoint","")))
            prefs.edit().putString("build_endpoint",endpoint).putString("base_url",endpoint).remove("token").remove("user").apply();
    }
    String baseUrl() {
        if(isLocal())return "local://device";
        String fallback = Build.FINGERPRINT.contains("generic") || Build.FINGERPRINT.contains("emulator")
                || Build.MODEL.contains("sdk") ? "http://10.0.2.2:8765" : "http://127.0.0.1:8765";
        return prefs.getString("base_url", BuildConfig.API_BASE_URL.isEmpty()?fallback:BuildConfig.API_BASE_URL);
    }
    void setBaseUrl(String value) throws Exception {
        if(value.trim().equals("local://device")){prefs.edit().putBoolean("use_remote",false).remove("token").remove("user").apply();return;}
        value = value.trim().replaceAll("/+$", "");
        URI uri = new URI(value);
        boolean local = "127.0.0.1".equals(uri.getHost()) || "10.0.2.2".equals(uri.getHost()) || "localhost".equals(uri.getHost());
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !("https".equals(uri.getScheme()) || (local && "http".equals(uri.getScheme()))))
            throw new Exception("Укажите HTTPS-адрес сервера или локальный адрес для демонстрации");
        prefs.edit().putBoolean("use_remote",true).putString("base_url", value).remove("token").remove("user").apply();
    }
    boolean isLocal(){return !prefs.getBoolean("use_remote",false);}
    JSONObject user() {
        try { return new JSONObject(prefs.getString("user", "{}")); } catch (Exception e) { return new JSONObject(); }
    }
    boolean signedIn() { return !prefs.getString("token", "").isEmpty(); }
    boolean landlord() { return "landlord".equals(user().optString("role")); }
    int userId() { return user().optInt("id"); }
    void saveSession(JSONObject response) throws Exception {
        prefs.edit().putString("token", response.getString("token")).putString("user", response.getJSONObject("user").toString()).apply();
    }
    void clearSession() { prefs.edit().remove("token").remove("user").apply(); }
    JSONObject request(String method, String path, JSONObject body) throws Exception {
        if(isLocal())return local.request(method,path,body,prefs.getString("token",""));
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(baseUrl() + path).openConnection();
            connection.setRequestMethod(method);
            connection.setConnectTimeout(7000); connection.setReadTimeout(12000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/json");
            String token = prefs.getString("token", "");
            if (!token.isEmpty()) connection.setRequestProperty("Authorization", "Bearer " + token);
            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setDoOutput(true); connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                connection.setFixedLengthStreamingMode(bytes.length);
                try (var stream = connection.getOutputStream()) { stream.write(bytes); }
            }
            int status = connection.getResponseCode();
            InputStream stream = status < 400 ? connection.getInputStream() : connection.getErrorStream();
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            if (stream != null) try (stream) {
                byte[] block = new byte[8192]; int count;
                while ((count = stream.read(block)) != -1) {
                    buffer.write(block, 0, count);
                    if (buffer.size() > 25_000_000) throw new Exception("Ответ сервера слишком большой");
                }
            }
            JSONObject result;
            try { result = new JSONObject(buffer.toString(StandardCharsets.UTF_8.name())); }
            catch (Exception e) { throw new Exception("Сервер вернул неожиданный ответ. Проверьте адрес подключения."); }
            if (status >= 300) throw new ApiException(status, result.optString("error", "Ошибка сервера"));
            return result;
        } catch (java.io.IOException e) {
            throw new Exception("Не удалось связаться с сервером. Проверьте подключение и адрес в настройках.");
        } finally { if (connection != null) connection.disconnect(); }
    }
    static JSONObject json(Object... pairs) {
        JSONObject data = new JSONObject();
        try { for (int i = 0; i < pairs.length; i += 2) data.put((String) pairs[i], pairs[i+1]); }
        catch (Exception e) { throw new IllegalArgumentException(e); }
        return data;
    }
    static final class ApiException extends Exception {
        final int status;
        ApiException(int status, String message) { super(message); this.status = status; }
    }
}
