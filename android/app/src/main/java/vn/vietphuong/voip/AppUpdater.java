package vn.vietphuong.voip;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.FileProvider;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Cập nhật trong ứng dụng từ GitHub Releases. Chỉ mở trình cài đặt của hệ thống sau khi tệp khớp
 * dung lượng, SHA-256, tên gói và chữ ký của ứng dụng đang chạy. Chỉ gọi từ luồng chính.
 */
final class AppUpdater {
    private static final String LATEST =
            "https://api.github.com/repos/phuongtrangpt/haos-voip-server/releases/latest";
    private static final String STATE = "update";
    private static final long INTERVAL_MS = 6 * 60 * 60_000L;
    private static final long RETRY_MS = 10 * 60_000L;
    private static final long MAX_APK_BYTES = 300L * 1024 * 1024;

    private static final class Info {
        UpdateRelease release;
        String url;
        String sha256;
        long size;
    }

    /** Lỗi có thông báo tiếng Việt cho người dùng. */
    private static final class Problem extends Exception {
        Problem(String message) {
            super(message);
        }
    }

    private final AppCompatActivity activity;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SharedPreferences state;
    private AlertDialog dialog;
    private boolean checking;
    private long attemptedAt;
    private volatile boolean cancelled;
    private boolean downloading;
    private boolean closed;

    AppUpdater(AppCompatActivity activity) {
        this.activity = activity;
        this.state = activity.getSharedPreferences(STATE, Context.MODE_PRIVATE);
    }

    /** Gọi ở onResume: tiếp tục cài sau khi cấp quyền, rồi tự kiểm tra nếu đến hạn. */
    void resume() {
        if (resumeInstall()) return;
        check(false);
    }

    void check(boolean manual) {
        if (closed || checking || downloading || (dialog != null && dialog.isShowing())) return;
        if (!manual) {
            long now = System.currentTimeMillis();
            long age = now - state.getLong("checked_at", 0);
            if (!state.getBoolean("auto_check", true) || ActiveCallService.busy()
                    || (age >= 0 && age < INTERVAL_MS) || (now - attemptedAt < RETRY_MS)) return;
            attemptedAt = now;
        } else {
            toast("Đang kiểm tra cập nhật…");
        }
        checking = true;
        File folder = folder(activity);
        new Thread(() -> {
            prune(folder);
            Info info = null;
            String problem = null;
            try {
                info = latest();
            } catch (Problem error) {
                problem = error.getMessage();
            } catch (IOException | JSONException error) {
                problem = "Không kiểm tra được cập nhật. Kiểm tra mạng rồi thử lại.";
            }
            Info found = info;
            String failure = problem;
            handler.post(() -> {
                checking = false;
                if (closed) return;
                if (failure != null) {
                    if (manual) toast(failure);
                    return;
                }
                state.edit().putLong("checked_at", System.currentTimeMillis()).apply();
                if (!found.release.newerThan(BuildConfig.VERSION_CODE)) {
                    if (manual) toast("Bạn đang dùng bản mới nhất.");
                } else if (manual || !ActiveCallService.busy()) {
                    offer(found);
                }
            });
        }, "app-update-check").start();
    }

    private static Info latest() throws IOException, JSONException, Problem {
        HttpsURLConnection request = open(LATEST);
        try {
            request.setRequestProperty("Accept", "application/vnd.github+json");
            int code = request.getResponseCode();
            if (code == 404) throw new Problem("Chưa có bản phát hành nào.");
            if (code == 403 || code == 429) throw new Problem("GitHub đang giới hạn lượt kiểm tra. Thử lại sau.");
            if (code != 200) throw new Problem("Máy chủ cập nhật đang lỗi (HTTP " + code + ").");
            String body;
            try (InputStream input = request.getInputStream();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                for (int count; (count = input.read(buffer)) != -1; ) {
                    if (output.size() + count > 1024 * 1024) throw new IOException("Response too large");
                    output.write(buffer, 0, count);
                }
                body = new String(output.toByteArray(), StandardCharsets.UTF_8);
            }
            JSONArray assets = new JSONObject(body).getJSONArray("assets");
            Info best = null;
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.getJSONObject(i);
                UpdateRelease release = UpdateRelease.parse(asset.optString("name"));
                String url = asset.optString("browser_download_url");
                long size = asset.optLong("size");
                if (release == null || !UpdateRelease.trustedUrl(url) || size <= 0 || size > MAX_APK_BYTES
                        || (best != null && !release.newerThan(best.release.versionCode))) continue;
                best = new Info();
                best.release = release;
                best.url = url;
                best.size = size;
                best.sha256 = asset.isNull("digest") ? null : UpdateRelease.sha256(asset.optString("digest"));
            }
            if (best == null) throw new Problem("Bản phát hành mới nhất không có tệp cài đặt phù hợp.");
            return best;
        } finally {
            request.disconnect();
        }
    }

    private void offer(Info info) {
        dialog = new MaterialAlertDialogBuilder(activity)
                .setTitle("Có bản cập nhật " + info.release.versionName)
                .setMessage(String.format(Locale.ROOT, "Bản dựng %d, dung lượng %.1f MB. Đang dùng %s (%d).",
                        info.release.versionCode, info.size / 1048576.0,
                        BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE))
                .setPositiveButton("Cập nhật ngay", (view, which) -> download(info))
                .setNegativeButton("Để sau", null)
                .show();
    }

    private void download(Info info) {
        cancelled = false;
        downloading = true;
        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(24 * activity.getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding / 2, padding, 0);
        ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        TextView percent = new TextView(activity);
        percent.setText("0%");
        content.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        content.addView(percent);
        dialog = new MaterialAlertDialogBuilder(activity).setTitle("Đang tải bản cập nhật")
                .setView(content).setCancelable(false)
                .setNegativeButton("Hủy", (view, which) -> cancelled = true).show();
        File folder = folder(activity);
        Context app = activity.getApplicationContext();
        new Thread(() -> {
            File target = new File(folder, "Call-Gia-Dinh-" + info.release.versionName + "-"
                    + info.release.versionCode + ".apk");
            String problem = null;
            try {
                fetch(info, target, value -> handler.post(() -> {
                    bar.setProgress(value);
                    percent.setText(value + "%");
                }));
                if (!cancelled) verify(app, target);
            } catch (Problem error) {
                problem = error.getMessage();
            } catch (IOException error) {
                Log.w("CallGiaDinh", "Tải cập nhật lỗi: " + error.getClass().getSimpleName());
                problem = "Tải bản cập nhật thất bại. Kiểm tra mạng và dung lượng trống.";
            }
            if (problem != null || cancelled) target.delete();
            String failure = problem;
            handler.post(() -> {
                downloading = false;
                if (closed || cancelled) return;
                dismiss();
                if (failure != null) {
                    dialog = new MaterialAlertDialogBuilder(activity).setTitle("Chưa cập nhật được")
                            .setMessage(failure).setPositiveButton("Đóng", null).show();
                } else {
                    install(target);
                }
            });
        }, "app-update-download").start();
    }

    private interface Progress {
        void update(int percent);
    }

    private void fetch(Info info, File target, Progress progress) throws IOException, Problem {
        File folder = target.getParentFile();
        if (folder == null || (!folder.isDirectory() && !folder.mkdirs())) throw new IOException("No cache");
        File partial = new File(folder, target.getName() + ".part");
        String address = info.url;
        try {
            for (int hop = 0; hop < 6; hop++) {
                if (!UpdateRelease.trustedUrl(address)) throw new Problem("Địa chỉ tải không phải của GitHub.");
                HttpsURLConnection request = open(address);
                try {
                    int code = request.getResponseCode();
                    if (code >= 300 && code < 400) {
                        String next = request.getHeaderField("Location");
                        if (next == null) throw new IOException("Redirect");
                        address = new URL(new URL(address), next).toString();
                        continue;
                    }
                    if (code != 200) throw new Problem("Máy chủ tải tệp trả lỗi HTTP " + code + ".");
                    MessageDigest hash = sha256();
                    long total = 0;
                    int shown = 0;
                    try (InputStream input = request.getInputStream();
                         OutputStream output = new FileOutputStream(partial)) {
                        byte[] buffer = new byte[32 * 1024];
                        for (int count; (count = input.read(buffer)) != -1; ) {
                            if (cancelled) return;
                            total += count;
                            if (total > info.size) throw new Problem("Tệp tải về sai dung lượng.");
                            output.write(buffer, 0, count);
                            hash.update(buffer, 0, count);
                            int value = (int) (total * 100 / info.size);
                            if (value != shown) {
                                shown = value;
                                progress.update(value);
                            }
                        }
                    }
                    if (total != info.size) throw new Problem("Tệp tải về chưa đủ dung lượng.");
                    if (info.sha256 != null && !info.sha256.equals(hex(hash.digest()))) {
                        throw new Problem("Tệp tải về sai mã kiểm tra.");
                    }
                    if ((target.exists() && !target.delete()) || !partial.renameTo(target)) {
                        throw new IOException("Rename");
                    }
                    return;
                } finally {
                    request.disconnect();
                }
            }
            throw new IOException("Too many redirects");
        } finally {
            partial.delete();
        }
    }

    /** Tên gói, chữ ký và versionCode phải phù hợp để cài đè. */
    @SuppressWarnings("deprecation")
    private static void verify(Context context, File apk) throws Problem {
        PackageManager manager = context.getPackageManager();
        int flags = PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_SIGNATURES;
        PackageInfo candidate = manager.getPackageArchiveInfo(apk.getPath(), flags);
        if (candidate == null || !context.getPackageName().equals(candidate.packageName)) {
            throw new Problem("Tệp tải về không phải bản cài của Call Gia đình.");
        }
        if (candidate.getLongVersionCode() <= BuildConfig.VERSION_CODE) {
            throw new Problem("Tệp tải về không mới hơn bản đang dùng.");
        }
        try {
            Set<Signature> installed = signers(manager.getPackageInfo(context.getPackageName(), flags));
            if (installed.isEmpty() || !installed.equals(signers(candidate))) {
                throw new Problem("Bản tải về khác chữ ký với bản đang cài. Giữ nguyên bản hiện tại.");
            }
        } catch (PackageManager.NameNotFoundException error) {
            throw new Problem("Không đọc được chữ ký của ứng dụng đang cài.");
        }
    }

    @SuppressWarnings("deprecation")
    private static Set<Signature> signers(PackageInfo info) {
        Signature[] values = info.signingInfo != null ? info.signingInfo.getApkContentsSigners() : info.signatures;
        return values == null ? new HashSet<>() : new HashSet<>(Arrays.asList(values));
    }

    private void install(File apk) {
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            state.edit().putString("pending_apk", apk.getName()).apply();
            dialog = new MaterialAlertDialogBuilder(activity).setTitle("Cần cho phép cài đặt")
                    .setMessage("Bật \"Cho phép từ nguồn này\" cho Call Gia đình, rồi quay lại để cài tiếp.")
                    .setPositiveButton("Mở cài đặt", (view, which) -> start(new Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + activity.getPackageName()))))
                    .setNegativeButton("Để sau", (view, which) -> state.edit().remove("pending_apk").apply())
                    .show();
            return;
        }
        state.edit().remove("pending_apk").apply();
        Uri uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".updates", apk);
        start(new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    }

    private boolean resumeInstall() {
        String name = state.getString("pending_apk", "");
        if (name.isEmpty() || closed || !activity.getPackageManager().canRequestPackageInstalls()) return false;
        state.edit().remove("pending_apk").apply();
        File apk = new File(folder(activity), name);
        if (UpdateRelease.parse(name) == null || !apk.isFile()) return false;
        dismiss();
        try {
            verify(activity, apk);
        } catch (Problem error) {
            return false;
        }
        install(apk);
        return true;
    }

    private void start(Intent intent) {
        try {
            activity.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException error) {
            toast("Không mở được trình cài đặt của Android.");
        }
    }

    void close() {
        closed = true;
        cancelled = true;
        dismiss();
    }

    private void dismiss() {
        if (dialog != null && dialog.isShowing()) dialog.dismiss();
        dialog = null;
    }

    private void toast(String text) {
        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show();
    }

    private static File folder(Context context) {
        return new File(context.getCacheDir(), "updates");
    }

    /** Xóa tệp tải dở và APK không còn mới hơn bản đang chạy. */
    private static void prune(File folder) {
        File[] files = folder.listFiles();
        if (files == null) return;
        for (File file : files) {
            UpdateRelease release = UpdateRelease.parse(file.getName());
            if (release == null || !release.newerThan(BuildConfig.VERSION_CODE)) file.delete();
        }
    }

    private static HttpsURLConnection open(String address) throws IOException {
        HttpsURLConnection request = (HttpsURLConnection) new URL(address).openConnection();
        request.setInstanceFollowRedirects(false);
        request.setConnectTimeout(10_000);
        request.setReadTimeout(30_000);
        request.setRequestProperty("User-Agent", "Call-Gia-Dinh-Android");
        return request;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private static String hex(byte[] value) {
        StringBuilder text = new StringBuilder();
        for (byte part : value) text.append(String.format(Locale.ROOT, "%02x", part & 0xff));
        return text.toString();
    }
}
