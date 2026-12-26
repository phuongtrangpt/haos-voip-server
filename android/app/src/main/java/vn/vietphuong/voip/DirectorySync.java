package vn.vietphuong.voip;

import android.content.Context;
import android.net.Uri;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

final class DirectorySync {
    static final String URL_KEY = "directory_url";
    static final String TOKEN_KEY = "directory_token";
    static final String TAG_KEY = "directory_etag";
    private static final int MAX_BYTES = 512 * 1024;

    static final class AccessDenied extends IOException {}

    static final class Snapshot {
        final String tag;
        final List<PhoneBook.Contact> contacts;

        Snapshot(String tag, List<PhoneBook.Contact> contacts) {
            this.tag = tag;
            this.contacts = contacts;
        }
    }

    /**
     * Gốc danh bạ: HTTPS, hoặc HTTP chỉ khi host là IP riêng dạng số trong mạng LAN.
     * Không cho tên miền HTTP, không userinfo, query hay fragment.
     */
    static boolean validEndpoint(String endpoint) {
        if (endpoint == null) return false;
        try {
            URI uri = new URI(endpoint);
            return uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawQuery() == null
                    && uri.getRawFragment() == null
                    && (uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))
                    && allowedScheme(uri);
        } catch (URISyntaxException error) {
            return false;
        }
    }

    /** https luôn được; http chỉ cho IP riêng (NetworkStatus.privateAddress). Không bao giờ lùi về http qua WAN. */
    static boolean allowedScheme(URI uri) {
        if ("https".equals(uri.getScheme())) return true;
        return "http".equals(uri.getScheme()) && uri.getHost() != null && NetworkStatus.privateAddress(uri.getHost());
    }

    /** Mở kết nối tới một địa chỉ danh bạ sau khi kiểm tra giao thức. Không theo chuyển hướng. */
    static HttpURLConnection openConnection(String address) throws IOException {
        URI uri;
        try {
            uri = new URI(address);
        } catch (URISyntaxException error) {
            throw new IOException("Địa chỉ danh bạ sai dạng");
        }
        if (!allowedScheme(uri)) throw new IOException("Địa chỉ danh bạ phải là HTTPS hoặc http trong mạng LAN");
        HttpURLConnection request = (HttpURLConnection) new URL(address).openConnection();
        request.setInstanceFollowRedirects(false);
        return request;
    }

    static Snapshot load(Context context, String endpoint, String token, String extension, String tag) throws Exception {
        if (!validEndpoint(endpoint)) throw new IOException("Invalid directory origin");
        String base = endpoint.replaceFirst("/$", "");
        HttpURLConnection request = null;
        byte[] body;
        String nextTag;
        try {
            int code;
            try {
                request = directory(base, token, extension, tag);
                code = request.getResponseCode();
            } catch (IOException first) {
                // Mạng yếu: thử lại một lần trước khi báo lỗi.
                if (request != null) request.disconnect();
                request = directory(base, token, extension, tag);
                code = request.getResponseCode();
            }
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED) return null;
            if (code == 401 || code == 403) throw new AccessDenied();
            if (code != HttpURLConnection.HTTP_OK) throw new IOException("Directory HTTP " + code);
            nextTag = request.getHeaderField("ETag");
            body = read(request);
        } finally {
            if (request != null) request.disconnect();
        }

        JSONObject directory = new JSONObject(new String(body, StandardCharsets.UTF_8));
        if (!extension.equals(directory.getString("account"))) throw new AccessDenied();
        JSONArray rows = directory.getJSONArray("contacts");
        File folder = new File(context.getFilesDir(), "directory-avatars");
        if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("Cannot create avatar cache");
        List<PhoneBook.Contact> contacts = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Set<String> used = new HashSet<>();
        boolean complete = true;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            String number = row.getString("number");
            String name = row.getString("name");
            String digest = row.getString("avatar");
            if (!number.matches("[1-9][0-9]{2,5}") || !seen.add(number)
                    || name.isEmpty() || name.length() > 100) throw new IOException("Invalid contact");
            String avatar = "";
            if (!digest.isEmpty()) {
                used.add(digest + ".jpg");
                try {
                    avatar = avatar(folder, base, token, digest);
                } catch (IOException error) {
                    // Một ảnh tải lỗi không được chặn cả danh bạ; lần đồng bộ sau tải lại.
                    complete = false;
                }
            }
            contacts.add(new PhoneBook.Contact(number, name, avatar));
        }
        if (complete) prune(folder, used);
        // Còn thiếu ảnh thì không lưu ETag, nếu không máy chủ sẽ trả 304 và ảnh không bao giờ được tải lại.
        return new Snapshot(!complete || nextTag == null ? "" : nextTag, contacts);
    }

    private static HttpURLConnection directory(String base, String token, String extension, String tag)
            throws IOException {
        HttpURLConnection request = connect(base + "/v1/directory", token);
        request.setRequestProperty("X-Family-Extension", extension);
        if (!tag.isEmpty()) request.setRequestProperty("If-None-Match", tag);
        return request;
    }

    /** Xóa ảnh cũ không còn liên hệ nào dùng. */
    private static void prune(File folder, Set<String> used) {
        File[] files = folder.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (file.getName().endsWith(".jpg") && !used.contains(file.getName())) file.delete();
        }
    }

    private static String avatar(File folder, String base, String token, String digest) throws Exception {
        if (!digest.matches("[0-9a-f]{64}")) throw new IOException("Invalid avatar identifier");
        File cached = new File(folder, digest + ".jpg");
        if (cached.isFile()) return Uri.fromFile(cached).toString();

        HttpURLConnection request = connect(base + "/v1/avatar/" + digest, token);
        byte[] body;
        try {
            if (request.getResponseCode() != HttpURLConnection.HTTP_OK) throw new IOException("Avatar unavailable");
            body = read(request);
        } finally {
            request.disconnect();
        }
        StringBuilder hash = new StringBuilder();
        for (byte value : MessageDigest.getInstance("SHA-256").digest(body)) {
            hash.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        if (!digest.contentEquals(hash)) throw new IOException("Avatar checksum mismatch");

        File temporary = File.createTempFile("avatar-", ".tmp", folder);
        try {
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                output.write(body);
            }
            if (!temporary.renameTo(cached)) throw new IOException("Cannot save avatar");
        } finally {
            temporary.delete();
        }
        return Uri.fromFile(cached).toString();
    }

    private static HttpURLConnection connect(String address, String token) throws IOException {
        HttpURLConnection request = openConnection(address);
        request.setConnectTimeout(DeviceSync.CONNECT_TIMEOUT_MS);
        request.setReadTimeout(DeviceSync.READ_TIMEOUT_MS);
        request.setRequestProperty("Authorization", "Bearer " + token);
        return request;
    }

    private static byte[] read(HttpURLConnection request) throws IOException {
        try (InputStream input = request.getInputStream();
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            for (int count; (count = input.read(buffer)) != -1; ) {
                if (output.size() + count > MAX_BYTES) throw new IOException("Directory response too large");
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }
}
