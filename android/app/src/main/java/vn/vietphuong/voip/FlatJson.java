package vn.vietphuong.voip;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Đọc nghiêm ngặt một đối tượng JSON phẳng: giá trị chỉ là chuỗi, true/false hoặc số nguyên.
 * Lớp thuần Java để kiểm thử bằng JUnit (org.json của Android không chạy trên JVM).
 * Thông báo lỗi không chứa nội dung đầu vào.
 */
final class FlatJson {
    private final String text;
    private int at;

    private FlatJson(String text) {
        this.text = text;
    }

    /** Trả map giữ thứ tự khóa; mỗi giá trị là String, Boolean hoặc Integer. Sai dạng thì ném IllegalArgumentException. */
    static Map<String, Object> parse(String text) {
        if (text == null) throw bad("rỗng");
        FlatJson reader = new FlatJson(text);
        reader.skipSpaces();
        Map<String, Object> values = reader.object();
        reader.skipSpaces();
        if (reader.at != text.length()) throw bad("thừa dữ liệu sau đối tượng");
        return values;
    }

    private Map<String, Object> object() {
        expect('{');
        Map<String, Object> values = new LinkedHashMap<>();
        skipSpaces();
        if (peek('}')) {
            at++;
            return values;
        }
        while (true) {
            skipSpaces();
            String key = string();
            skipSpaces();
            expect(':');
            skipSpaces();
            if (values.containsKey(key)) throw bad("khóa bị trùng");
            values.put(key, value());
            skipSpaces();
            if (peek(',')) {
                at++;
                continue;
            }
            expect('}');
            return values;
        }
    }

    private Object value() {
        if (at >= text.length()) throw bad("thiếu giá trị");
        char c = text.charAt(at);
        if (c == '"') return string();
        if (text.startsWith("true", at)) {
            at += 4;
            return Boolean.TRUE;
        }
        if (text.startsWith("false", at)) {
            at += 5;
            return Boolean.FALSE;
        }
        if (c == '-' || (c >= '0' && c <= '9')) return integer();
        throw bad("kiểu giá trị không được hỗ trợ");
    }

    private Integer integer() {
        int start = at;
        if (peek('-')) at++;
        int digitsStart = at;
        while (at < text.length() && isDigit(text.charAt(at))) at++;
        int digits = at - digitsStart;
        if (digits == 0 || digits > 9 || (digits > 1 && text.charAt(digitsStart) == '0')) {
            throw bad("số nguyên sai dạng");
        }
        return Integer.valueOf(text.substring(start, at));
    }

    private String string() {
        expect('"');
        StringBuilder out = new StringBuilder();
        while (true) {
            if (at >= text.length()) throw bad("chuỗi chưa đóng");
            char c = text.charAt(at++);
            if (c == '"') return out.toString();
            if (c < 0x20) throw bad("ký tự điều khiển trong chuỗi");
            if (c != '\\') {
                out.append(c);
                continue;
            }
            if (at >= text.length()) throw bad("escape chưa đầy đủ");
            char escaped = text.charAt(at++);
            switch (escaped) {
                case '"': case '\\': case '/': out.append(escaped); break;
                case 'b': out.append('\b'); break;
                case 'f': out.append('\f'); break;
                case 'n': out.append('\n'); break;
                case 'r': out.append('\r'); break;
                case 't': out.append('\t'); break;
                case 'u': out.append(unicode()); break;
                default: throw bad("escape không hợp lệ");
            }
        }
    }

    private char unicode() {
        if (at + 4 > text.length()) throw bad("\\u thiếu chữ số");
        int code = 0;
        for (int i = 0; i < 4; i++) {
            int digit = Character.digit(text.charAt(at + i), 16);
            if (digit < 0) throw bad("\\u sai chữ số");
            code = code * 16 + digit;
        }
        at += 4;
        return (char) code;
    }

    private void skipSpaces() {
        while (at < text.length() && " \t\r\n".indexOf(text.charAt(at)) >= 0) at++;
    }

    private boolean peek(char expected) {
        return at < text.length() && text.charAt(at) == expected;
    }

    private void expect(char expected) {
        if (!peek(expected)) throw bad("thiếu ký tự '" + expected + "'");
        at++;
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static IllegalArgumentException bad(String reason) {
        return new IllegalArgumentException("JSON sai dạng: " + reason);
    }
}
