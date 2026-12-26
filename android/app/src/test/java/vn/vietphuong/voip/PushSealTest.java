package vn.vietphuong.voip;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import org.junit.Test;

public class PushSealTest {
    // Vector chung với tổng đài (docs/cau-noi-push.md mục 3).
    private static final String PASSWORD = "mat-khau-kiem-thu-0123456789";
    private static final String EXTENSION = "102";
    private static final byte[] NONCE = hex("000102030405060708090a0b");
    private static final String PLAIN = "{\"event\":\"chat_message\",\"extension\":\"102\",\"body\":\"Chào\"}";
    private static final String BOX = "AAECAwQFBgcICQoLdSitfMvcsjcwvizA607BET-W8PZ2fM7nPe2v8ohU1u8xrbiJJA1llC5ZvKjlJzU3ceCi0WmMGylo2Q_99ticqf-S3iHN4sKxYg";

    @Test public void sealMatchesContractVector() throws Exception {
        assertEquals(BOX, PushSeal.seal(PASSWORD, EXTENSION, NONCE, PLAIN));
    }

    @Test public void openReturnsPlaintextFields() {
        Map<String, String> values = PushSeal.open(PASSWORD, EXTENSION, BOX);
        assertEquals("chat_message", values.get("event"));
        assertEquals("102", values.get("extension"));
        assertEquals("Chào", values.get("body"));
        assertEquals(3, values.size());
    }

    @Test public void roundTripWithRandomNonce() throws Exception {
        byte[] nonce = new byte[PushSeal.NONCE_BYTES];
        new java.security.SecureRandom().nextBytes(nonce);
        String plain = "{\"event\":\"incoming_call\",\"extension\":\"101\",\"call\":\"0123456789abcdef0123456789abcdef\"}";
        String box = PushSeal.seal("mot-mat-khau-dai-du-20-ky-tu", "101", nonce, plain);
        Map<String, String> values = PushSeal.open("mot-mat-khau-dai-du-20-ky-tu", "101", box);
        assertEquals("incoming_call", values.get("event"));
        assertEquals("0123456789abcdef0123456789abcdef", values.get("call"));
    }

    @Test public void wrongPasswordOrExtensionIsRejected() {
        assertNull(PushSeal.open("mat-khau-sai-hoan-toan-0000000", EXTENSION, BOX));
        assertNull(PushSeal.open(PASSWORD, "103", BOX));
        assertNull(PushSeal.open("", EXTENSION, BOX));
        assertNull(PushSeal.open(PASSWORD, "", BOX));
        assertNull(PushSeal.open(null, EXTENSION, BOX));
    }

    @Test public void tamperedOrTruncatedBoxIsRejected() {
        // Đổi một ký tự giữa hộp: GCM phải từ chối.
        char[] tampered = BOX.toCharArray();
        tampered[50] = tampered[50] == 'A' ? 'B' : 'A';
        assertNull(PushSeal.open(PASSWORD, EXTENSION, new String(tampered)));
        // Hộp cụt: không đủ nonce + tag + một byte dữ liệu.
        assertNull(PushSeal.open(PASSWORD, EXTENSION, BOX.substring(0, 40)));
        assertNull(PushSeal.open(PASSWORD, EXTENSION, BOX.substring(0, BOX.length() - 2)));
        assertNull(PushSeal.open(PASSWORD, EXTENSION, null));
        assertNull(PushSeal.open(PASSWORD, EXTENSION, "AAAA"));
    }

    @Test public void invalidBoxAlphabetIsRejected() {
        assertNull(PushSeal.open(PASSWORD, EXTENSION, BOX + "=="));
        assertNull(PushSeal.open(PASSWORD, EXTENSION, BOX.replace('-', '+')));
        assertNull(PushSeal.open(PASSWORD, EXTENSION, BOX + " "));
    }

    @Test public void nestedSealedEventIsRejected() throws Exception {
        String nested = "{\"event\":\"sealed\",\"v\":\"1\",\"box\":\"" + BOX + "\"}";
        String box = PushSeal.seal(PASSWORD, EXTENSION, NONCE, nested);
        assertNull(PushSeal.open(PASSWORD, EXTENSION, box));
    }

    @Test public void nonStringValueIsRejected() throws Exception {
        String box = PushSeal.seal(PASSWORD, EXTENSION, NONCE, "{\"event\":\"busy_missed\",\"id\":1}");
        assertNull(PushSeal.open(PASSWORD, EXTENSION, box));
    }

    @Test public void garbageAfterDecryptionIsRejected() throws Exception {
        String box = PushSeal.seal(PASSWORD, EXTENSION, NONCE, "khong phai json");
        assertNull(PushSeal.open(PASSWORD, EXTENSION, box));
    }

    /** RFC 5869, ca kiểm thử 1: đối chiếu HKDF tự viết với chuẩn. */
    @Test public void hkdfMatchesRfc5869TestCase1() throws Exception {
        byte[] ikm = new byte[22];
        java.util.Arrays.fill(ikm, (byte) 0x0b);
        byte[] okm = PushSeal.hkdf(ikm, hex("000102030405060708090a0b0c"), hex("f0f1f2f3f4f5f6f7f8f9"), 42);
        assertArrayEquals(hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"), okm);
    }

    @Test public void boxPatternAcceptsVectorAndRejectsPadding() {
        assertTrue(BOX.matches(PushSeal.BOX_PATTERN));
        assertFalse(BOX.concat("=").matches(PushSeal.BOX_PATTERN));
    }

    private static byte[] hex(String value) {
        byte[] out = new byte[value.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(value.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }
}
