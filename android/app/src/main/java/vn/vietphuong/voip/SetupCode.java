package vn.vietphuong.voip;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Mã QR thiết lập (docs/cau-noi-push.md mục 5): "callgiadinh:" + base64url không đệm của JSON
 * {"v":1,"host","tls","ext","pw","dir","code"}.
 *
 * Kiểm tra chặt như nhập tay. Thông báo lỗi không kèm giá trị trong mã (có mật khẩu).
 * Lớp thuần Java để kiểm thử bằng JUnit.
 */
final class SetupCode {
    static final String PREFIX = "callgiadinh:";
    static final int MAX_LENGTH = 4096;
    private static final String BROKEN = "Mã QR bị hỏng hoặc không đầy đủ. Thử quét lại hoặc nhập tay.";
    private static final Set<String> KEYS = new HashSet<>(Arrays.asList("v", "host", "tls", "ext", "pw", "dir", "code"));

    final String host;
    final boolean tls;
    final String extension;
    final String password;
    final String directoryUrl;
    final String directoryCode;

    private SetupCode(String host, boolean tls, String extension, String password,
                      String directoryUrl, String directoryCode) {
        this.host = host;
        this.tls = tls;
        this.extension = extension;
        this.password = password;
        this.directoryUrl = directoryUrl;
        this.directoryCode = directoryCode;
    }

    /** Phân tích và kiểm tra nội dung quét được. Sai thì ném IllegalArgumentException kèm thông báo tiếng Việt. */
    static SetupCode parse(String raw) {
        if (raw == null) throw new IllegalArgumentException("Mã QR trống.");
        String text = raw.trim();
        if (text.length() > MAX_LENGTH || !text.startsWith(PREFIX)) {
            throw new IllegalArgumentException("Đây không phải mã thiết lập của Call Gia đình.");
        }
        String payload = text.substring(PREFIX.length());
        if (!payload.matches("[A-Za-z0-9_-]{2,4096}")) throw new IllegalArgumentException(BROKEN);
        Map<String, Object> values;
        try {
            String json = new String(Base64.getUrlDecoder().decode(payload), StandardCharsets.UTF_8);
            values = FlatJson.parse(json);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException(BROKEN);
        }
        for (String key : values.keySet()) {
            if (!KEYS.contains(key)) throw new IllegalArgumentException("Mã QR có trường lạ, không dùng được.");
        }
        if (!Integer.valueOf(1).equals(values.get("v"))) {
            throw new IllegalArgumentException("Mã QR thuộc phiên bản không được hỗ trợ. Cập nhật ứng dụng.");
        }
        boolean tls = bool(values, "tls");
        String host = string(values, "host");
        if (!NetworkStatus.validHost(host, tls)) {
            throw new IllegalArgumentException(tls
                    ? "Tên miền máy chủ trong mã QR không hợp lệ."
                    : "Máy chủ không mã hóa chỉ dùng được với IP trong mạng nội bộ.");
        }
        String extension = string(values, "ext");
        if (!extension.matches("[1-9][0-9]{2,5}")) throw new IllegalArgumentException("Số máy lẻ trong mã QR không hợp lệ.");
        String password = string(values, "pw");
        if (!password.matches("[A-Za-z0-9_-]{20,96}")) throw new IllegalArgumentException("Mật khẩu SIP trong mã QR không hợp lệ.");
        String directory = string(values, "dir");
        if (!DirectorySync.validEndpoint(directory)) {
            throw new IllegalArgumentException("Địa chỉ danh bạ trong mã QR không an toàn. Cần HTTPS, hoặc http với IP trong mạng nội bộ.");
        }
        String code = string(values, "code");
        if (!code.matches("[A-Za-z0-9_-]{43}")) throw new IllegalArgumentException("Mã đồng bộ trong mã QR không hợp lệ.");
        return new SetupCode(host, tls, extension, password, directory, code);
    }

    private static String string(Map<String, Object> values, String key) {
        Object value = values.get(key);
        if (!(value instanceof String)) throw new IllegalArgumentException(BROKEN);
        return (String) value;
    }

    private static boolean bool(Map<String, Object> values, String key) {
        Object value = values.get(key);
        if (!(value instanceof Boolean)) throw new IllegalArgumentException(BROKEN);
        return (Boolean) value;
    }
}
