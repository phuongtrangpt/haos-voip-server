package vn.vietphuong.voip;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Tin báo tệp và tin điều khiển trong chat (docs/chat-truc-tiep.md mục 2). Lớp thuần Java để kiểm thử bằng JUnit.
 * Mọi thứ đọc được từ tin là dữ liệu của máy khác nên không tin cậy.
 */
final class FileOffer {
    static final int MAX_BODY = 1000;
    static final int MAX_NAME = 120;
    static final String GENERIC = "application/octet-stream";
    private static final String FILE_PREFIX = "#cgd-file:1:";
    private static final String NEED_PREFIX = "#cgd-need:1:";
    private static final int MAX_MIME = 100;
    private static final List<String> IMAGES = Arrays.asList("image/jpeg", "image/png", "image/webp",
            "image/gif", "image/heic", "image/heif", "image/bmp", "image/avif");

    final String id;
    final byte[] key;
    final String name;
    final long size;
    final String mime;

    FileOffer(String id, byte[] key, String name, long size, String mime) {
        if (!validId(id) || key.length != FileCrypto.KEY || !FileCrypto.validSize(size)) {
            throw new IllegalArgumentException("Tin báo tệp sai dạng");
        }
        this.id = id;
        this.key = key;
        this.name = cleanName(name);
        this.size = size;
        this.mime = cleanMime(mime);
    }

    static boolean validId(String id) {
        return id != null && id.matches("[a-f0-9]{32}");
    }

    static boolean isImage(String mime) {
        return IMAGES.contains(mime);
    }

    /** Chữ hiện trong đoạn chat, danh sách chat và thông báo. */
    static String label(String name, String mime) {
        return isImage(mime) ? "📷 Ảnh" : "📎 " + name;
    }

    /** Dung lượng dễ đọc, dấu phẩy thập phân. */
    static String sizeText(long size) {
        if (size < 1024) return size + " B";
        if (size < 1024 * 1024) return (size + 512) / 1024 + " KB";
        return String.format(Locale.ROOT, "%.1f", size / 1048576.0).replace('.', ',') + " MB";
    }

    static String encodeKey(byte[] key) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(key);
    }

    static byte[] decodeKey(String key) {
        return Base64.getUrlDecoder().decode(key);
    }

    String body() {
        String json = "{\"id\":\"" + id + "\",\"k\":\"" + encodeKey(key) + "\",\"n\":\"" + name
                + "\",\"s\":\"" + size + "\",\"m\":\"" + mime + "\"}";
        // Dòng đầu không có dấu ngoặc tròn: tổng đài trước 0.3.2 cắt hoặc làm mất tin có ")" rồi ":".
        String body = "📎 " + name.replace('(', '[').replace(')', ']') + ", " + sizeText(size)
                + ". Cập nhật ứng dụng để nhận tệp.\n" + FILE_PREFIX
                + Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
        // Tên và mime đã bị giới hạn nên không thể vượt; kiểm tra để lộ ngay lỗi lập trình.
        if (bytes(body) > MAX_BODY) throw new IllegalStateException("Tin báo tệp quá dài");
        return body;
    }

    /** Trả null khi không phải tin báo tệp hợp lệ; khi đó tin được hiện như chữ thường. */
    static FileOffer parse(String body) {
        if (body == null || bytes(body) > MAX_BODY) return null;
        int line = body.indexOf('\n');
        if (line < 0 || !body.startsWith(FILE_PREFIX, line + 1)) return null;
        try {
            byte[] raw = Base64.getUrlDecoder().decode(body.substring(line + 1 + FILE_PREFIX.length()));
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
            Map<String, Object> values = FlatJson.parse(json);
            if (!values.keySet().equals(new HashSet<>(Arrays.asList("id", "k", "n", "s", "m")))) return null;
            for (Object value : values.values()) if (!(value instanceof String)) return null;
            String size = (String) values.get("s");
            if (!size.matches("[1-9][0-9]{0,8}")) return null;
            return new FileOffer((String) values.get("id"), decodeKey((String) values.get("k")),
                    (String) values.get("n"), Long.parseLong(size), (String) values.get("m"));
        } catch (IllegalArgumentException | CharacterCodingException error) {
            return null;
        }
    }

    static String need(String id) {
        return NEED_PREFIX + id;
    }

    /** Tin điều khiển, kể cả khi sai dạng: không bao giờ hiện hay báo. */
    static boolean isNeed(String body) {
        return body.startsWith(NEED_PREFIX);
    }

    /** Mã tệp máy kia đang xin gửi lại, hoặc null khi sai dạng. */
    static String neededId(String body) {
        String id = isNeed(body) ? body.substring(NEED_PREFIX.length()).trim() : null;
        return validId(id) ? id : null;
    }

    /** Chữ người dùng gõ không được thành tin điều khiển: chèn dấu cách trước mọi dòng bắt đầu bằng "#cgd-". */
    static String defuse(String text) {
        return text.replaceAll("(?m)^#cgd-", " #cgd-");
    }

    /**
     * Tên tệp an toàn: không dấu phân cách đường dẫn, ký tự điều khiển hay ký tự đảo chiều chữ, không bắt đầu
     * bằng dấu chấm, không rỗng, tối đa MAX_NAME byte UTF-8 và giữ phần mở rộng.
     */
    static String cleanName(String name) {
        StringBuilder out = new StringBuilder();
        String source = name == null ? "" : name;
        for (int at = 0; at < source.length(); ) {
            int code = source.codePointAt(at);
            at += Character.charCount(code);
            int type = Character.getType(code);
            if (type == Character.CONTROL || type == Character.SURROGATE || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR || type == Character.FORMAT) continue;
            out.appendCodePoint("/\\:*?\"<>|".indexOf(code) >= 0 ? '_' : code);
        }
        String clean = out.toString().replaceAll("\\.{2,}", ".").replaceAll("^[.\\s]+|[.\\s]+$", "");
        if (clean.isEmpty()) return "tep";
        int dot = clean.lastIndexOf('.');
        String extension = dot > 0 && bytes(clean.substring(dot)) <= 20 ? clean.substring(dot) : "";
        String stem = clean.substring(0, clean.length() - extension.length());
        int room = MAX_NAME - bytes(extension);
        while (bytes(stem) > room) stem = stem.substring(0, stem.offsetByCodePoints(stem.length(), -1));
        return stem + extension;
    }

    static String cleanMime(String mime) {
        String value = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
        return value.length() <= MAX_MIME && value.matches("[a-z0-9][a-z0-9.+_-]*/[a-z0-9][a-z0-9.+_-]*")
                ? value : GENERIC;
    }

    static int bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }
}
