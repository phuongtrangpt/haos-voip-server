package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.Test;

public class SetupCodeTest {
    // Mã đồng bộ dài đúng 43 ký tự (base64url của 32 byte), theo docs/cau-noi-push.md.
    private static final String CODE = "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG";

    private static String qr(String json) {
        return SetupCode.PREFIX + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    private static String json(String host, String tls, String ext, String pw, String dir, String code) {
        return "{\"v\":1,\"host\":\"" + host + "\",\"tls\":" + tls + ",\"ext\":\"" + ext + "\",\"pw\":\"" + pw
                + "\",\"dir\":\"" + dir + "\",\"code\":\"" + code + "\"}";
    }

    @Test public void parsesLanPayload() {
        SetupCode setup = SetupCode.parse(qr(json("192.168.1.10", "false", "101", "mat-khau-tong-dai-20ky",
                "http://192.168.1.10:8100", CODE)));
        assertEquals("192.168.1.10", setup.host);
        assertFalse(setup.tls);
        assertEquals("101", setup.extension);
        assertEquals("mat-khau-tong-dai-20ky", setup.password);
        assertEquals("http://192.168.1.10:8100", setup.directoryUrl);
        assertEquals(CODE, setup.directoryCode);
    }

    @Test public void parsesInternetPayloadWithHttpsDirectory() {
        SetupCode setup = SetupCode.parse(qr(json("voip.example.com", "true", "102", "mat-khau-tong-dai-20ky",
                "https://danhba.example.com", CODE)));
        assertTrue(setup.tls);
        assertEquals("https://danhba.example.com", setup.directoryUrl);
    }

    @Test public void acceptsSurroundingWhitespace() {
        assertEquals("101", SetupCode.parse("  " + qr(json("192.168.1.10", "false", "101",
                "mat-khau-tong-dai-20ky", "http://192.168.1.10:8100", CODE)) + "\n").extension);
    }

    @Test public void rejectsWrongPrefixAndBrokenPayload() {
        String good = qr(json("192.168.1.10", "false", "101", "mat-khau-tong-dai-20ky", "http://192.168.1.10:8100", CODE));
        String[] bad = {
            null, "", "callgiadinh", good.replace("callgiadinh:", "callgiadinh;"), "https://example.com",
            "callgiadinh:", "callgiadinh:!!!", "callgiadinh:" + new String(new char[4200]).replace((char) 0, (char) 65), good + "=",
            qr("{\"v\":1}"), qr("[1,2]"), qr("{\"v\":1,\"host\":\"192.168.1.10\"")
        };
        for (String text : bad) {
            assertRejected(text);
        }
    }

    @Test public void rejectsWrongVersionTypesAndExtraKeys() {
        assertRejected(qr(json("192.168.1.10", "false", "101", "mat-khau-tong-dai-20ky",
                "http://192.168.1.10:8100", CODE).replace("\"v\":1", "\"v\":2")));
        assertRejected(qr(json("192.168.1.10", "\"false\"", "101", "mat-khau-tong-dai-20ky",
                "http://192.168.1.10:8100", CODE)));
        assertRejected(qr(json("192.168.1.10", "false", "101", "mat-khau-tong-dai-20ky",
                "http://192.168.1.10:8100", CODE).replace("}", ",\"x\":\"1\"}")));
    }

    @Test public void rejectsPublicHostWithoutTls() {
        assertRejected(qr(json("203.0.113.5", "false", "101", "mat-khau-tong-dai-20ky",
                "http://192.168.1.10:8100", CODE)));
    }

    @Test public void rejectsInvalidHostnameWithTls() {
        assertRejected(qr(json("192.168.1.10_", "true", "101", "mat-khau-tong-dai-20ky",
                "https://danhba.example.com", CODE)));
        assertRejected(qr(json("voip example.com", "true", "101", "mat-khau-tong-dai-20ky",
                "https://danhba.example.com", CODE)));
    }

    @Test public void rejectsBadExtensionPasswordAndCode() {
        assertRejected(qr(json("192.168.1.10", "false", "0101", "mat-khau-tong-dai-20ky",
                "http://192.168.1.10:8100", CODE)));
        assertRejected(qr(json("192.168.1.10", "false", "101", "ngan", "http://192.168.1.10:8100", CODE)));
        assertRejected(qr(json("192.168.1.10", "false", "101", "mat-khau-tong-dai-20ky",
                "http://192.168.1.10:8100", "ngan")));
    }

    @Test public void rejectsUnsafeDirectory() {
        assertRejected(qr(json("192.168.1.10", "false", "101", "mat-khau-tong-dai-20ky",
                "http://danhba.example.com:8100", CODE)));
        assertRejected(qr(json("192.168.1.10", "false", "101", "mat-khau-tong-dai-20ky",
                "http://203.0.113.9:8100", CODE)));
    }

    private static void assertRejected(String text) {
        try {
            SetupCode.parse(text);
            fail("Phải từ chối mã QR này");
        } catch (IllegalArgumentException expected) {
            // Đúng: thông báo tiếng Việt, không kèm mật khẩu.
            assertFalse(expected.getMessage() == null || expected.getMessage().contains("mat-khau"));
        }
    }
}
