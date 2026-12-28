package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public class RecipientRulesTest {
    private static final String OWN = "101";

    private static PhoneBook.Contact c(String number, String name) {
        return new PhoneBook.Contact(number, name, "");
    }

    private static List<PhoneBook.Contact> book() {
        return Arrays.asList(
                c("101", "Bố"),
                c("102", "Mẹ"),
                c("103", "Đức Anh"),
                c("104", "Ông Nội"),
                c("105", "Dương Thị Hoa"));
    }

    @Test
    public void boDauVaDoiDVaHoaThuong() {
        assertEquals("duc anh", RecipientRules.fold("  Đức Anh "));
        assertEquals("duong thi hoa", RecipientRules.fold("Dương Thị Hoa"));
        assertEquals("ong noi", RecipientRules.fold("Ông Nội"));
        // Gõ không dấu hoặc không đủ dấu đều tìm được.
        assertEquals(Arrays.asList("103"), numbers(RecipientRules.visible(book(), OWN, "duc")));
        assertEquals(Arrays.asList("103"), numbers(RecipientRules.visible(book(), OWN, "ĐỨC")));
        assertEquals(Arrays.asList("103"), numbers(RecipientRules.visible(book(), OWN, "Đức anh")));
        assertEquals(Arrays.asList("104"), numbers(RecipientRules.visible(book(), OWN, "ong noi")));
    }

    @Test
    public void tenVaSoDeuTimDuoc() {
        assertEquals(Arrays.asList("105"), numbers(RecipientRules.visible(book(), OWN, "hoa")));
        assertEquals(Arrays.asList("102"), numbers(RecipientRules.visible(book(), OWN, "102")));
        // Chữ "ư" và "ơ" có dấu móc vẫn bỏ dấu đúng.
        assertEquals("duong", RecipientRules.fold("Dương"));
        assertEquals("nguoi", RecipientRules.fold("Người"));
    }

    @Test
    public void khongHienMayLeCuaMinh() {
        List<PhoneBook.Contact> all = book();
        // Danh sách rỗng khi tìm: không có bố (101) vì đó là máy của mình.
        assertFalse(numbers(RecipientRules.visible(all, OWN, "")).contains(OWN));
        assertEquals(Arrays.asList("102", "103", "104", "105"), numbers(RecipientRules.visible(all, OWN, "")));
        assertTrue(RecipientRules.visible(all, OWN, "Bố").isEmpty());
        // Gõ đúng số của mình thì không có dòng số lạ.
        assertFalse(RecipientRules.strangerRow(all, OWN, "101"));
    }

    @Test
    public void soLaHopLeHienDongRieng() {
        List<PhoneBook.Contact> all = book();
        assertTrue(RecipientRules.strangerRow(all, OWN, "555"));
        assertTrue(RecipientRules.strangerRow(all, OWN, " 123456 "));
        // Số đã có trong danh bạ thì không hiện dòng số lạ.
        assertFalse(RecipientRules.strangerRow(all, OWN, "102"));
        // Không đúng định dạng số máy lẻ (quá ngắn, bắt đầu bằng 0, chữ, quá dài) thì không hiện.
        assertFalse(RecipientRules.strangerRow(all, OWN, "55"));
        assertFalse(RecipientRules.strangerRow(all, OWN, "0555"));
        assertFalse(RecipientRules.strangerRow(all, OWN, "5a5"));
        assertFalse(RecipientRules.strangerRow(all, OWN, "1234567"));
        assertFalse(RecipientRules.strangerRow(all, OWN, ""));
        assertFalse(RecipientRules.strangerRow(all, OWN, null));
    }

    @Test
    public void danhBaTrong() {
        List<PhoneBook.Contact> empty = Collections.emptyList();
        assertTrue(RecipientRules.visible(empty, OWN, "").isEmpty());
        assertTrue(RecipientRules.visible(empty, OWN, "Mẹ").isEmpty());
        // Danh bạ trống vẫn cho nhắn số lạ hợp lệ.
        assertTrue(RecipientRules.strangerRow(empty, OWN, "102"));
        // Danh bạ chỉ có máy của mình thì coi như trống.
        List<PhoneBook.Contact> onlyMe = Collections.singletonList(c(OWN, "Bố"));
        assertTrue(RecipientRules.visible(onlyMe, OWN, "").isEmpty());
    }

    private static List<String> numbers(List<PhoneBook.Contact> contacts) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        for (PhoneBook.Contact contact : contacts) out.add(contact.number);
        return out;
    }
}
