package vn.vietphuong.voip;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Mã hóa từng mảnh tệp bằng AES-256-GCM (docs/chat-truc-tiep.md mục 3). Lớp thuần Java để kiểm thử bằng JUnit.
 * Nonce là số mảnh nên mỗi khóa chỉ được dùng cho đúng một tệp không đổi.
 */
final class FileCrypto {
    static final int CHUNK = 524_288;
    static final int TAG = 16;
    static final int KEY = 32;
    static final long MAX_SIZE = 200L * 1024 * 1024;

    private FileCrypto() {
    }

    static byte[] newKey() {
        byte[] key = new byte[KEY];
        new SecureRandom().nextBytes(key);
        return key;
    }

    static boolean validSize(long size) {
        return size > 0 && size <= MAX_SIZE;
    }

    static int chunks(long size) {
        if (!validSize(size)) throw new IllegalArgumentException("Kích thước tệp ngoài giới hạn");
        return (int) ((size + CHUNK - 1) / CHUNK);
    }

    /** Số byte gốc của mảnh; chỉ mảnh cuối mới có thể ngắn hơn CHUNK. */
    static int chunkLength(long size, int index) {
        if (index < 0 || index >= chunks(size)) throw new IllegalArgumentException("Số mảnh ngoài phạm vi");
        return (int) Math.min(CHUNK, size - (long) index * CHUNK);
    }

    static byte[] seal(byte[] key, String id, long size, int index, byte[] plain) throws GeneralSecurityException {
        if (plain.length != chunkLength(size, index)) throw new GeneralSecurityException("Sai độ dài mảnh");
        return cipher(Cipher.ENCRYPT_MODE, key, id, size, index).doFinal(plain);
    }

    /** Giải và xác thực một mảnh; sai khóa, mã, số mảnh, kích thước hay nội dung đều ném lỗi. */
    static byte[] open(byte[] key, String id, long size, int index, byte[] sealed) throws GeneralSecurityException {
        if (sealed.length != chunkLength(size, index) + TAG) throw new GeneralSecurityException("Sai độ dài mảnh");
        return cipher(Cipher.DECRYPT_MODE, key, id, size, index).doFinal(sealed);
    }

    private static Cipher cipher(int mode, byte[] key, String id, long size, int index)
            throws GeneralSecurityException {
        if (key.length != KEY) throw new GeneralSecurityException("Sai độ dài khóa");
        byte[] nonce = ByteBuffer.allocate(12).putLong(0).putInt(index).array();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG * 8, nonce));
        cipher.updateAAD(("call-gia-dinh/file/v1|" + id + "|" + size + "|" + index)
                .getBytes(StandardCharsets.UTF_8));
        return cipher;
    }
}
