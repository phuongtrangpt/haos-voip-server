package vn.vietphuong.voip;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;

import java.security.GeneralSecurityException;
import java.util.Random;
import org.junit.Test;

public class FileCryptoTest {
    private static final String ID = "0123456789abcdef0123456789abcdef";
    private static final long SIZE = FileCrypto.CHUNK * 2L + 7;
    private final byte[] key = FileCrypto.newKey();

    private static byte[] plain(int length) {
        byte[] data = new byte[length];
        new Random(length).nextBytes(data);
        return data;
    }

    @Test public void roundTripIncludingShortLastChunk() throws Exception {
        assertEquals(3, FileCrypto.chunks(SIZE));
        for (int i = 0; i < 3; i++) {
            byte[] data = plain(FileCrypto.chunkLength(SIZE, i));
            byte[] sealed = FileCrypto.seal(key, ID, SIZE, i, data);
            assertEquals(data.length + FileCrypto.TAG, sealed.length);
            assertArrayEquals(data, FileCrypto.open(key, ID, SIZE, i, sealed));
        }
        assertEquals(7, FileCrypto.chunkLength(SIZE, 2));
    }

    @Test public void chunkCountsAtBoundaries() {
        assertEquals(1, FileCrypto.chunks(1));
        assertEquals(1, FileCrypto.chunks(FileCrypto.CHUNK));
        assertEquals(2, FileCrypto.chunks(FileCrypto.CHUNK + 1L));
        assertEquals(400, FileCrypto.chunks(FileCrypto.MAX_SIZE));
        assertFalse(FileCrypto.validSize(0));
        assertFalse(FileCrypto.validSize(FileCrypto.MAX_SIZE + 1));
        assertThrows(IllegalArgumentException.class, () -> FileCrypto.chunks(0));
        assertThrows(IllegalArgumentException.class, () -> FileCrypto.chunkLength(SIZE, 3));
        assertThrows(IllegalArgumentException.class, () -> FileCrypto.chunkLength(SIZE, -1));
    }

    @Test public void wrongContextFailsAuthentication() throws Exception {
        byte[] sealed = FileCrypto.seal(key, ID, SIZE, 0, plain(FileCrypto.CHUNK));
        String other = "f" + ID.substring(1);
        assertThrows(GeneralSecurityException.class, () -> FileCrypto.open(key, other, SIZE, 0, sealed));
        assertThrows(GeneralSecurityException.class, () -> FileCrypto.open(key, ID, SIZE, 1, sealed));
        assertThrows(GeneralSecurityException.class, () -> FileCrypto.open(key, ID, SIZE + 1, 0, sealed));
        assertThrows(GeneralSecurityException.class,
                () -> FileCrypto.open(FileCrypto.newKey(), ID, SIZE, 0, sealed));
        sealed[5] ^= 1;
        assertThrows(GeneralSecurityException.class, () -> FileCrypto.open(key, ID, SIZE, 0, sealed));
        assertThrows(GeneralSecurityException.class, () -> FileCrypto.open(key, ID, SIZE, 0, new byte[3]));
    }

    /** Dựng lại bản mã từ các con số ghi trong hợp đồng (nonce, AAD). */
    @Test public void nonceAndAadFollowContract() throws Exception {
        byte[] zero = new byte[FileCrypto.KEY];
        javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(zero, "AES"),
                new javax.crypto.spec.GCMParameterSpec(128, new byte[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2}));
        cipher.updateAAD(("call-gia-dinh/file/v1|" + ID + "|1048583|2").getBytes("UTF-8"));
        assertArrayEquals(cipher.doFinal(plain(7)), FileCrypto.seal(zero, ID, SIZE, 2, plain(7)));
    }
}
