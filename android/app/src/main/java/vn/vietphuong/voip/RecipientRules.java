package vn.vietphuong.voip;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Quy tắc chọn người nhận tin nhắn mới, tách khỏi Android để kiểm thử đơn vị.
 *
 * - Danh sách không bao gồm máy lẻ của chính máy này.
 * - Tìm theo tên hoặc số, không phân biệt hoa thường và dấu tiếng Việt (kể cả đ/Đ thành d).
 * - Gõ đúng một số máy lẻ hợp lệ mà không có trong danh bạ thì vẫn cho nhắn, nhưng chỉ khi người dùng chạm vào.
 */
final class RecipientRules {
    /** Số máy lẻ hợp lệ, giống quy tắc của tổng đài và của ChatPanel.openConversation. */
    static final String NUMBER = "[1-9][0-9]{2,5}";

    private RecipientRules() {
    }

    /** Chuẩn hóa để so sánh: bỏ dấu, đ thành d, chữ thường, gộp khoảng trắng. */
    static String fold(String text) {
        if (text == null) return "";
        String s = text.replace('đ', 'd').replace('Đ', 'd').toLowerCase(Locale.ROOT);
        // Tách dấu thành ký tự riêng (NFD) rồi bỏ các dấu kết hợp U+0300–U+036F.
        s = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replaceAll("[\\u0300-\\u036f]", "");
        return s.trim().replaceAll("\\s+", " ");
    }

    /** Danh bạ sau khi bỏ máy lẻ của chính máy này và lọc theo chữ người dùng gõ (trống thì lấy tất cả). */
    static List<PhoneBook.Contact> visible(List<PhoneBook.Contact> all, String own, String query) {
        String q = fold(query);
        List<PhoneBook.Contact> out = new ArrayList<>();
        for (PhoneBook.Contact contact : all) {
            if (contact.number.equals(own)) continue;
            if (q.isEmpty() || fold(contact.name).contains(q) || contact.number.contains(q)) out.add(contact);
        }
        return out;
    }

    /**
     * Có nên hiện dòng "nhắn số này dù không có trong danh bạ" hay không: người dùng gõ đúng một số máy lẻ hợp lệ,
     * số đó không phải máy này và không có trong danh bạ.
     */
    static boolean strangerRow(List<PhoneBook.Contact> all, String own, String query) {
        String number = query == null ? "" : query.trim();
        if (!number.matches(NUMBER) || number.equals(own)) return false;
        for (PhoneBook.Contact contact : all) {
            if (contact.number.equals(number)) return false;
        }
        return true;
    }
}
