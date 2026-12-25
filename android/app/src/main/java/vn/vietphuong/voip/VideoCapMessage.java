package vn.vietphuong.voip;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Thông điệp báo trần video từ máy nhận sang máy gửi (SIP MESSAGE trong hội thoại).
 *
 * Thân JSON: {"v":1,"max_kbps":<int>,"max_height":<int>}. Bên gửi kiểm tra chặt: sai phiên bản, số ngoài
 * khoảng (100-4000 kbps, 180-1080 px) thì bỏ tin. Đọc JSON bằng regex để kiểm thử JVM không cần org.json.
 * Gửi và nhận qua SIP MESSAGE trong hội thoại của cuộc gọi (CallSession), không dùng cho chat gia đình.
 */
final class VideoCapMessage {
    static final String SUBTYPE = "vnd.callgiadinh.video+json";
    static final String CONTENT_TYPE = "application/" + SUBTYPE;
    static final int VERSION = 1;
    static final int MIN_KBPS = 100;
    static final int MAX_KBPS = 4000;
    static final int MIN_HEIGHT = 180;
    static final int MAX_HEIGHT = 1080;

    private static final Pattern VERSION_PATTERN = Pattern.compile("\"v\"\\s*:\\s*(-?\\d+)");
    private static final Pattern KBPS_PATTERN = Pattern.compile("\"max_kbps\"\\s*:\\s*(-?\\d+)");
    private static final Pattern HEIGHT_PATTERN = Pattern.compile("\"max_height\"\\s*:\\s*(-?\\d+)");

    /** Trần đã kiểm tra; kbps và height đều nằm trong khoảng cho phép. */
    static final class Cap {
        final int maxKbps;
        final int maxHeight;

        Cap(int maxKbps, int maxHeight) {
            this.maxKbps = maxKbps;
            this.maxHeight = maxHeight;
        }
    }

    private VideoCapMessage() {
    }

    static String encode(int maxKbps, int maxHeight) {
        return "{\"v\":" + VERSION + ",\"max_kbps\":" + maxKbps + ",\"max_height\":" + maxHeight + "}";
    }

    /** Trả về trần hợp lệ, hoặc null nếu thân sai định dạng, sai phiên bản hay số ngoài khoảng. */
    static Cap decode(String body) {
        if (body == null) return null;
        Integer version = number(VERSION_PATTERN, body);
        Integer kbps = number(KBPS_PATTERN, body);
        Integer height = number(HEIGHT_PATTERN, body);
        if (version == null || kbps == null || height == null) return null;
        if (version != VERSION) return null;
        if (kbps < MIN_KBPS || kbps > MAX_KBPS) return null;
        if (height < MIN_HEIGHT || height > MAX_HEIGHT) return null;
        return new Cap(kbps, height);
    }

    /**
     * Đổi trần nhận được thành mức: từ 720 px là CAO, từ 480 px là VỪA, từ 360 px là VỪA-THẤP (480x360), còn lại
     * là THẤP. Tương thích hai chiều: bản 1177 không biết VỪA-THẤP nên coi 360 px là THẤP, chỉ gửi nhỏ hơn một chút.
     */
    static VideoQuality.Level levelOf(Cap cap) {
        if (cap.maxHeight >= 720) return VideoQuality.Level.HIGH;
        if (cap.maxHeight >= 480) return VideoQuality.Level.MID;
        if (cap.maxHeight >= 360) return VideoQuality.Level.MID_LOW;
        return VideoQuality.Level.LOW;
    }

    private static Integer number(Pattern pattern, String body) {
        Matcher m = pattern.matcher(body);
        if (!m.find()) return null;
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
