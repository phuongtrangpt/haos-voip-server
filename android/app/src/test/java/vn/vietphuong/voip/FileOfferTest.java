package vn.vietphuong.voip;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.Test;

public class FileOfferTest {
    private static final String ID = "0123456789abcdef0123456789abcdef";
    private final byte[] key = FileCrypto.newKey();

    private static String wrap(String json) {
        return "x\n#cgd-file:1:" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    private String json(String id, String size, String name) {
        return "{\"id\":\"" + id + "\",\"k\":\"" + FileOffer.encodeKey(key) + "\",\"n\":\"" + name
                + "\",\"s\":\"" + size + "\",\"m\":\"image/jpeg\"}";
    }

    @Test public void roundTrip() {
        String body = new FileOffer(ID, key, "ảnh nhà.jpg", 2_411_725, "image/jpeg").body();
        assertTrue(body.startsWith("📎 ảnh nhà.jpg, 2,3 MB. Cập nhật ứng dụng để nhận tệp.\n#cgd-file:1:"));
        FileOffer offer = FileOffer.parse(body);
        assertNotNull(offer);
        assertEquals(ID, offer.id);
        assertArrayEquals(key, offer.key);
        assertEquals("ảnh nhà.jpg", offer.name);
        assertEquals(2_411_725, offer.size);
        assertEquals("image/jpeg", offer.mime);
    }

    @Test public void bodyHasNoParenthesesButKeepsRealName() {
        String body = new FileOffer(ID, key, "anh (1).jpg", 2_411_725, "image/jpeg").body();
        assertTrue(body.startsWith("📎 anh [1].jpg, 2,3 MB. Cập nhật ứng dụng để nhận tệp.\n"));
        assertFalse(body.contains("(") || body.contains(")"));
        assertEquals("anh (1).jpg", FileOffer.parse(body).name);
    }

    @Test public void longVietnameseNameFitsAndKeepsExtension() {
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < 80; i++) name.append("Tiệc mừng thọ ông bà nội ");
        String mime = "application/vnd.openxmlformats-officedocument.presentationml.presentation";
        FileOffer offer = new FileOffer(ID, key, name + ".pptx", FileCrypto.MAX_SIZE, mime);
        assertTrue(offer.name.endsWith(".pptx"));
        assertTrue(FileOffer.bytes(offer.name) <= FileOffer.MAX_NAME);
        assertTrue(FileOffer.bytes(offer.body()) <= FileOffer.MAX_BODY);
        assertEquals(offer.name, FileOffer.parse(offer.body()).name);
    }

    @Test public void hostileNamesAreCleaned() {
        for (String name : new String[]{"../../etc/passwd", "..", ".", "", " ", "a/b\\c", "\u0000x", "..\\..\\a.exe",
                ".part", "a\nb", "\u202Egpj.exe", "\uD800", "a....b", "/", null}) {
            String clean = FileOffer.cleanName(name);
            assertFalse(clean.isEmpty());
            assertFalse(clean.startsWith("."));
            assertFalse(clean.contains(".."));
            assertFalse(clean.matches("(?s).*[/\\\\\\p{Cntrl}\u202E].*"));
            assertEquals(clean, FileOffer.cleanName(clean));
        }
        assertEquals("gpj.exe", FileOffer.cleanName("\u202Egpj.exe"));
        assertEquals("tep", FileOffer.cleanName(".."));
    }

    @Test public void malformedOffersStayText() {
        assertNotNull(FileOffer.parse(wrap(json(ID, "5", "a.jpg"))));
        assertNull(FileOffer.parse(null));
        assertNull(FileOffer.parse("chào"));
        // Dòng báo tệp phải nằm ở dòng thứ hai.
        assertNull(FileOffer.parse(wrap(json(ID, "5", "a")).substring(2)));
        assertNull(FileOffer.parse("x\n#cgd-file:1:!!!"));
        assertNull(FileOffer.parse(wrap("{}")));
        assertNull(FileOffer.parse(wrap(json("../" + ID.substring(3), "5", "a"))));
        assertNull(FileOffer.parse(wrap(json(ID, "0", "a"))));
        assertNull(FileOffer.parse(wrap(json(ID, "-5", "a"))));
        assertNull(FileOffer.parse(wrap(json(ID, "209715201", "a"))));
        assertNull(FileOffer.parse(wrap(json(ID, "5", "a").replace("\"5\"", "5"))));
        assertNull(FileOffer.parse(wrap(json(ID, "5", "a").replace("}", ",\"x\":\"1\"}"))));
        assertNull(FileOffer.parse(wrap(json(ID, "5", "a").replace(FileOffer.encodeKey(key), "AAAA"))));
    }

    @Test public void untrustedNameAndMimeAreSanitizedOnParse() {
        FileOffer offer = FileOffer.parse(wrap(json(ID, "5", "../a.jpg").replace("image/jpeg", "text/html; x=<b>")));
        assertNotNull(offer);
        assertFalse(offer.name.contains("/"));
        assertEquals(FileOffer.GENERIC, offer.mime);
    }

    @Test public void needMessages() {
        assertEquals(ID, FileOffer.neededId(FileOffer.need(ID)));
        assertTrue(FileOffer.isNeed("#cgd-need:1:hỏng"));
        assertNull(FileOffer.neededId("#cgd-need:1:hỏng"));
        assertFalse(FileOffer.isNeed("a #cgd-need:1:" + ID));
    }

    @Test public void typedTextNeverBecomesControl() {
        assertFalse(FileOffer.isNeed(FileOffer.defuse(FileOffer.need(ID))));
        String offer = new FileOffer(ID, key, "a.jpg", 5, "image/jpeg").body();
        assertNull(FileOffer.parse(FileOffer.defuse(offer)));
        assertEquals("chào #cgd-need", FileOffer.defuse("chào #cgd-need"));
    }

    @Test public void sizes() {
        assertEquals("900 B", FileOffer.sizeText(900));
        assertEquals("2 KB", FileOffer.sizeText(2048));
        assertEquals("200,0 MB", FileOffer.sizeText(FileCrypto.MAX_SIZE));
    }
}
