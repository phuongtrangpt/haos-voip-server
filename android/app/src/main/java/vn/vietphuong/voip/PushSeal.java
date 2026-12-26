package vn.vietphuong.voip;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Giải mã gói Push niêm phong (docs/cau-noi-push.md mục 3).
 *
 * Khóa = HKDF-SHA256(IKM = mật khẩu SIP, salt = "call-gia-dinh/push/v1", info = số máy lẻ, 32 byte).
 * Dữ liệu = AES-256-GCM, nonce 12 byte, tag 16 byte, AAD = "call-gia-dinh/push/v1".
 * Hộp = base64url không đệm của nonce || ciphertext || tag.
 *
 * Lớp thuần Java (không dùng API Android) để kiểm thử bằng JUnit. Không bao giờ ghi khóa,
 * mật khẩu hay bản rõ ra log; mọi lỗi đều trả null để người gọi bỏ qua gói tin.
 */
final class PushSeal {
    static final String CONTEXT = "call-gia-dinh/push/v1";
    static final int NONCE_BYTES = 12;
    static final int TAG_BYTES = 16;
    static final int KEY_BYTES = 32;
    static final String BOX_PATTERN = "[A-Za-z0-9_-]{40,3400}";
    private static final byte[] SALT = CONTEXT.getBytes(StandardCharsets.UTF_8);
    private static final byte[] AAD = CONTEXT.getBytes(StandardCharsets.UTF_8);

    private PushSeal() {
    }

    /**
     * Mở một hộp niêm phong. Trả các trường của bản rõ (đều là chuỗi), hoặc null nếu sai mật khẩu,
     * sai máy lẻ, hộp hỏng hoặc bản rõ lồng event "sealed".
     */
    static Map<String, String> open(String password, String extension, String box) {
        try {
            if (password == null || password.isEmpty() || extension == null || extension.isEmpty()
                    || box == null || !box.matches(BOX_PATTERN)) {
                return null;
            }
            byte[] raw = Base64.getUrlDecoder().decode(box);
            if (raw.length < NONCE_BYTES + TAG_BYTES + 1) return null;
            byte[] key = key(password, extension);
            byte[] nonce = Arrays.copyOfRange(raw, 0, NONCE_BYTES);
            byte[] sealed = Arrays.copyOfRange(raw, NONCE_BYTES, raw.length);
            byte[] plain = aead(Cipher.DECRYPT_MODE, key, nonce, sealed);
            Map<String, Object> values = FlatJson.parse(new String(plain, StandardCharsets.UTF_8));
            Map<String, String> strings = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : values.entrySet()) {
                if (!(entry.getValue() instanceof String)) return null;
                strings.put(entry.getKey(), (String) entry.getValue());
            }
            // Bản rõ không được là một gói niêm phong khác.
            if ("sealed".equals(strings.get("event"))) return null;
            return strings;
        } catch (GeneralSecurityException | IllegalArgumentException error) {
            return null;
        }
    }

    /** Niêm phong một bản rõ. Chỉ dùng trong kiểm thử để đối chiếu với vector của tổng đài. */
    static String seal(String password, String extension, byte[] nonce, String plaintext)
            throws GeneralSecurityException {
        if (nonce.length != NONCE_BYTES) throw new IllegalArgumentException("Nonce phải 12 byte");
        byte[] sealed = aead(Cipher.ENCRYPT_MODE, key(password, extension), nonce,
                plaintext.getBytes(StandardCharsets.UTF_8));
        byte[] raw = new byte[nonce.length + sealed.length];
        System.arraycopy(nonce, 0, raw, 0, nonce.length);
        System.arraycopy(sealed, 0, raw, nonce.length, sealed.length);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private static byte[] key(String password, String extension) throws GeneralSecurityException {
        return hkdf(password.getBytes(StandardCharsets.UTF_8), SALT,
                extension.getBytes(StandardCharsets.UTF_8), KEY_BYTES);
    }

    private static byte[] aead(int mode, byte[] key, byte[] nonce, byte[] input) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BYTES * 8, nonce));
        cipher.updateAAD(AAD);
        return cipher.doFinal(input);
    }

    /** HKDF theo RFC 5869 với HMAC-SHA256, viết tay để không thêm thư viện. */
    static byte[] hkdf(byte[] ikm, byte[] salt, byte[] info, int length) throws GeneralSecurityException {
        if (length < 1 || length > 255 * 32) throw new IllegalArgumentException("Độ dài khóa không hợp lệ");
        byte[] prk = hmac(salt, ikm);
        byte[] okm = new byte[length];
        byte[] previous = new byte[0];
        int written = 0;
        for (int counter = 1; written < length; counter++) {
            byte[] block = new byte[previous.length + info.length + 1];
            System.arraycopy(previous, 0, block, 0, previous.length);
            System.arraycopy(info, 0, block, previous.length, info.length);
            block[block.length - 1] = (byte) counter;
            previous = hmac(prk, block);
            int count = Math.min(previous.length, length - written);
            System.arraycopy(previous, 0, okm, written, count);
            written += count;
        }
        return okm;
    }

    private static byte[] hmac(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }
}
