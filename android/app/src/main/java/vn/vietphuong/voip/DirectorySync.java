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
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.net.ssl.HttpsURLConnection;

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

    static boolean validEndpoint(String endpoint) {
        try {
            java.net.URI uri = new java.net.URI(endpoint);
            return "https".equals(uri.getScheme()) && uri.getHost() != null
                    && uri.getRawUserInfo() == null && uri.getRawQuery() == null
                    && uri.getRawFragment() == null
                    && (uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()));
        } catch (java.net.URISyntaxException error) {
            return false;
        }
    }

    static Snapshot load(Context context, String endpoint, String token, String extension, String tag) throws Exception {
        if (!validEndpoint(endpoint)) throw new IOException("Invalid directory origin");
        String base = endpoint.replaceFirst("/$", "");
        HttpsURLConnection request = connect(base + "/v1/directory", token);
        request.setRequestProperty("X-Family-Extension", extension);
        byte[] body;
        String nextTag;
        try {
            if (!tag.isEmpty()) request.setRequestProperty("If-None-Match", tag);
            int code = request.getResponseCode();
            if (code == HttpsURLConnection.HTTP_NOT_MODIFIED) return null;
            if (code == 401 || code == 403) throw new AccessDenied();
            if (code != HttpsURLConnection.HTTP_OK) throw new IOException("Directory HTTP " + code);
            nextTag = request.getHeaderField("ETag");
            body = read(request);
        } finally {
            request.disconnect();
        }

        JSONObject directory = new JSONObject(new String(body, StandardCharsets.UTF_8));
        if (!extension.equals(directory.getString("account"))) throw new AccessDenied();
        JSONArray rows = directory.getJSONArray("contacts");
        File folder = new File(context.getFilesDir(), "directory-avatars");
        if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("Cannot create avatar cache");
        List<PhoneBook.Contact> contacts = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            String number = row.getString("number");
            String name = row.getString("name");
            String digest = row.getString("avatar");
            if (!number.matches("[1-9][0-9]{2,5}") || !seen.add(number)
                    || name.isEmpty() || name.length() > 100) throw new IOException("Invalid contact");
            String avatar = digest.isEmpty() ? "" : avatar(folder, base, token, digest);
            contacts.add(new PhoneBook.Contact(number, name, avatar));
        }
        return new Snapshot(nextTag == null ? "" : nextTag, contacts);
    }

    private static String avatar(File folder, String base, String token, String digest) throws Exception {
        if (!digest.matches("[0-9a-f]{64}")) throw new IOException("Invalid avatar identifier");
        File cached = new File(folder, digest + ".jpg");
        if (cached.isFile()) return Uri.fromFile(cached).toString();

        HttpsURLConnection request = connect(base + "/v1/avatar/" + digest, token);
        byte[] body;
        try {
            if (request.getResponseCode() != HttpsURLConnection.HTTP_OK) throw new IOException("Avatar unavailable");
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

    private static HttpsURLConnection connect(String address, String token) throws IOException {
        HttpsURLConnection request = (HttpsURLConnection) new URL(address).openConnection();
        request.setInstanceFollowRedirects(false);
        request.setConnectTimeout(5000);
        request.setReadTimeout(5000);
        request.setRequestProperty("Authorization", "Bearer " + token);
        return request;
    }

    private static byte[] read(HttpsURLConnection request) throws IOException {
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
