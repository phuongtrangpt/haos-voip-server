package vn.vietphuong.voip;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Quy tắc thuần Java cho tệp đính kèm trên GitHub Releases (hợp đồng với workflow phát hành). */
final class UpdateRelease {
    private static final Pattern ASSET = Pattern.compile(
            "Call-Gia-Dinh-([0-9][0-9A-Za-z.+-]{0,40})-([1-9][0-9]{0,8})\\.apk");
    private static final Pattern DIGEST = Pattern.compile("(?i)sha256:([0-9a-f]{64})");

    final String versionName;
    final int versionCode;

    private UpdateRelease(String versionName, int versionCode) {
        this.versionName = versionName;
        this.versionCode = versionCode;
    }

    /** Trả null nếu tên tệp không đúng dạng Call-Gia-Dinh-&lt;versionName&gt;-&lt;versionCode&gt;.apk. */
    static UpdateRelease parse(String assetName) {
        if (assetName == null) return null;
        Matcher match = ASSET.matcher(assetName);
        return match.matches() ? new UpdateRelease(match.group(1), Integer.parseInt(match.group(2))) : null;
    }

    boolean newerThan(int installedCode) {
        return versionCode > installedCode;
    }

    /** SHA-256 chữ thường từ trường digest của asset, hoặc null nếu GitHub không cung cấp. */
    static String sha256(String digest) {
        if (digest == null) return null;
        Matcher match = DIGEST.matcher(digest);
        return match.matches() ? match.group(1).toLowerCase(Locale.ROOT) : null;
    }

    /** Chỉ HTTPS tới GitHub, kể cả sau khi chuyển hướng. */
    static boolean trustedUrl(String url) {
        try {
            URI uri = new URI(url);
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null || uri.getRawUserInfo() != null
                    || (uri.getPort() != -1 && uri.getPort() != 443)) return false;
            host = host.toLowerCase(Locale.ROOT);
            return host.equals("github.com") || host.equals("api.github.com")
                    || host.endsWith(".githubusercontent.com");
        } catch (URISyntaxException | NullPointerException error) {
            return false;
        }
    }
}
