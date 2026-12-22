package vn.vietphuong.voip;

import android.content.Context;
import android.content.SharedPreferences;
import com.google.android.gms.tasks.Tasks;
import com.google.firebase.FirebaseApp;
import com.google.firebase.messaging.FirebaseMessaging;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * API thiết bị của danh bạ (PLAN-V0.2 mục 3.1): đăng ký Push token, nhịp tim và presence.
 * Mọi lời gọi mạng chạy trên luồng nền. Không ghi token hay mã đồng bộ ra log.
 */
final class DeviceSync {
    /** Một luồng duy nhất để DELETE luôn chạy trước PUT kế tiếp. */
    static final ExecutorService QUEUE = Executors.newSingleThreadExecutor();

    /** 3G chập chờn: bắt tay TLS có thể mất vài giây, nên không rút ngắn hơn mức này. */
    static final int CONNECT_TIMEOUT_MS = 6_000;
    static final int READ_TIMEOUT_MS = 8_000;
    private static final String STATE = "device_sync";
    private static final long REPEAT_MS = 10 * 60_000L;
    private static final long PENDING_DELETE_MS = 7 * 24 * 60 * 60_000L;

    enum Result { OK, RETRY, MISSING, DENIED }

    static final class Config {
        final String url;
        final String code;
        final String extension;

        Config(String url, String code, String extension) {
            this.url = url;
            this.code = code;
            this.extension = extension;
        }

        boolean sameAs(Config other) {
            return other != null && url.equals(other.url) && code.equals(other.code)
                    && extension.equals(other.extension);
        }
    }

    static final class Presence {
        final Map<String, String> statuses;
        final boolean stale;
        final int maxAgeSeconds;

        Presence(Map<String, String> statuses, boolean stale, int maxAgeSeconds) {
            this.statuses = statuses;
            this.stale = stale;
            this.maxAgeSeconds = maxAgeSeconds;
        }
    }

    static final class Response {
        final int code;
        final String body;

        Response(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    private DeviceSync() {
    }

    /** Trả null khi chưa cấu hình đủ đồng bộ danh bạ. */
    static Config config(Context context) {
        SharedPreferences preferences = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        String url = preferences.getString(DirectorySync.URL_KEY, "");
        String code = preferences.getString(DirectorySync.TOKEN_KEY, "");
        String extension = preferences.getString("extension", "");
        if (code.isEmpty() || extension.isEmpty() || !DirectorySync.validEndpoint(url)) return null;
        return new Config(url.replaceFirst("/$", ""), code, extension);
    }

    private static SharedPreferences state(Context context) {
        return context.getSharedPreferences(STATE, Context.MODE_PRIVATE);
    }

    /** true khi máy chủ danh bạ là bản cũ, chưa có API thiết bị. */
    static boolean serverTooOld(Context context) {
        return state(context).getBoolean("api_missing", false);
    }

    /** Đăng ký token ở luồng nền; thất bại do mạng thì giao WorkManager thử lại. */
    static void registerAsync(Context context) {
        Context app = context.getApplicationContext();
        QUEUE.execute(() -> {
            if (register(app, false) == Result.RETRY) DeviceWorker.retryRegistration(app);
        });
    }

    /** Lấy token FCM rồi PUT lên danh bạ. Chỉ gọi từ luồng nền. */
    static Result register(Context context, boolean force) {
        if (!flushDelete(context)) return Result.RETRY;
        Config config = config(context);
        if (config == null || FirebaseApp.getApps(context).isEmpty()) return Result.OK;
        String token;
        try {
            token = Tasks.await(FirebaseMessaging.getInstance().getToken(), 20, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return Result.RETRY;
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException error) {
            return Result.RETRY;
        }
        if (token == null || !token.matches("[A-Za-z0-9_:-]{20,4096}")) return Result.RETRY;
        SharedPreferences state = state(context);
        String key = digest(config.url + '\n' + config.extension + '\n' + config.code + '\n' + token);
        long age = System.currentTimeMillis() - state.getLong("registered_at", 0);
        // Máy chủ giới hạn 10 lần/phút: không gửi lại cùng nội dung quá dày.
        if (!force && key.equals(state.getString("registered_key", "")) && age >= 0 && age < REPEAT_MS) {
            return Result.OK;
        }
        try {
            JSONObject body = new JSONObject().put("push_token", token).put("platform", "android")
                    .put("app_version", BuildConfig.VERSION_NAME).put("version_code", BuildConfig.VERSION_CODE);
            Result result = result(send(config, "PUT", "/v1/device/push-token", body.toString()).code);
            state.edit().putBoolean("api_missing", result == Result.MISSING).apply();
            if (result == Result.OK) {
                state.edit().putString("registered_key", key)
                        .putLong("registered_at", System.currentTimeMillis()).apply();
            }
            return result;
        } catch (IOException | JSONException error) {
            return Result.RETRY;
        }
    }

    /** Gỡ token của cấu hình cũ trước khi đổi máy lẻ, mã đồng bộ hoặc địa chỉ danh bạ. */
    static void release(Context context, Config old) {
        if (old == null) return;
        Context app = context.getApplicationContext();
        state(app).edit().remove("registered_key").putString("delete_url", old.url)
                .putString("delete_code", old.code).putString("delete_extension", old.extension)
                .putLong("delete_since", System.currentTimeMillis()).apply();
        QUEUE.execute(() -> {
            if (!flushDelete(app)) DeviceWorker.retryRegistration(app);
        });
    }

    /** Trả false khi còn lệnh DELETE cần thử lại. */
    private static boolean flushDelete(Context context) {
        SharedPreferences state = state(context);
        String url = state.getString("delete_url", "");
        if (url.isEmpty()) return true;
        Config old = new Config(url, state.getString("delete_code", ""), state.getString("delete_extension", ""));
        Config current = config(context);
        boolean done = System.currentTimeMillis() - state.getLong("delete_since", 0) > PENDING_DELETE_MS
                // Người dùng đã quay về đúng cấu hình cũ: không xóa token đang dùng.
                || old.sameAs(current);
        if (!done) {
            try {
                done = result(send(old, "DELETE", "/v1/device/push-token", null).code) != Result.RETRY;
            } catch (IOException error) {
                // Cùng máy lẻ thì PUT kế tiếp ghi đè token, không cần chờ DELETE.
                done = current != null && current.extension.equals(old.extension);
            }
        }
        if (done) {
            state.edit().remove("delete_url").remove("delete_code").remove("delete_extension")
                    .remove("delete_since").apply();
        }
        return done;
    }

    static Result heartbeat(Context context, boolean foreground) {
        Config config = config(context);
        if (config == null) return Result.OK;
        try {
            Result result = result(send(config, "POST", "/v1/device/heartbeat",
                    "{\"app_state\":\"" + (foreground ? "foreground" : "background") + "\"}").code);
            state(context).edit().putBoolean("api_missing", result == Result.MISSING).apply();
            return result;
        } catch (IOException error) {
            return Result.RETRY;
        }
    }

    /** Trả null khi máy chủ không có presence hoặc từ chối: giao diện ẩn đèn, không đoán. */
    static Presence presence(Config config) throws IOException {
        Response response;
        try {
            response = send(config, "GET", "/v1/presence", null);
        } catch (IOException first) {
            // Mạng chập chờn: thử lại một lần, lần sau nữa để chu kỳ hỏi kế tiếp lo.
            response = send(config, "GET", "/v1/presence", null);
        }
        Result result = result(response.code);
        if (result == Result.MISSING || result == Result.DENIED) return null;
        if (result != Result.OK) throw new IOException("Presence HTTP " + response.code);
        try {
            JSONObject root = new JSONObject(response.body);
            if (root.getInt("version") != 1 || !config.extension.equals(root.getString("account"))) return null;
            JSONObject rows = root.getJSONObject("statuses");
            Map<String, String> statuses = new HashMap<>();
            for (java.util.Iterator<String> numbers = rows.keys(); numbers.hasNext(); ) {
                String number = numbers.next();
                statuses.put(number, rows.getString(number));
            }
            return new Presence(statuses, root.optBoolean("stale", false), root.optInt("max_age_seconds", 15));
        } catch (JSONException error) {
            throw new IOException("Presence JSON", error);
        }
    }

    private static Result result(int code) {
        if (code >= 200 && code < 300) return Result.OK;
        if (code == 404 || code == 405) return Result.MISSING;
        if (code == 408 || code == 429 || code >= 500) return Result.RETRY;
        return Result.DENIED;
    }

    private static Response send(Config config, String method, String path, String json) throws IOException {
        HttpsURLConnection request = (HttpsURLConnection) new URL(config.url + path).openConnection();
        try {
            request.setInstanceFollowRedirects(false);
            request.setConnectTimeout(CONNECT_TIMEOUT_MS);
            request.setReadTimeout(READ_TIMEOUT_MS);
            request.setRequestMethod(method);
            request.setRequestProperty("Authorization", "Bearer " + config.code);
            request.setRequestProperty("X-Family-Extension", config.extension);
            if (json != null) {
                byte[] body = json.getBytes(StandardCharsets.UTF_8);
                request.setRequestProperty("Content-Type", "application/json");
                request.setDoOutput(true);
                request.setFixedLengthStreamingMode(body.length);
                try (OutputStream output = request.getOutputStream()) {
                    output.write(body);
                }
            }
            int code = request.getResponseCode();
            String text = "";
            if (code == 200) {
                try (InputStream input = request.getInputStream();
                     ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                    byte[] buffer = new byte[4096];
                    for (int count; (count = input.read(buffer)) != -1; ) {
                        if (output.size() + count > 128 * 1024) throw new IOException("Response too large");
                        output.write(buffer, 0, count);
                    }
                    text = new String(output.toByteArray(), StandardCharsets.UTF_8);
                }
            }
            return new Response(code, text);
        } finally {
            request.disconnect();
        }
    }

    private static String digest(String value) {
        try {
            return android.util.Base64.encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)), android.util.Base64.NO_WRAP);
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
