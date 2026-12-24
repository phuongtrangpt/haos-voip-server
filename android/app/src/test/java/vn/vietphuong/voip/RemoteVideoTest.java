package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;

import org.junit.Test;

public class RemoteVideoTest {
    @Test public void noRemoteSdpOffersNothing() {
        assertFalse(RemoteVideo.NONE.present);
        assertFalse(RemoteVideo.NONE.offersVideo());
        assertFalse(RemoteVideo.NONE.sends());
        assertFalse(RemoteVideo.of(false, true, "SendRecv").sends());
    }

    @Test public void sendingDirectionsAreSendRecvAndSendOnly() {
        assertTrue(RemoteVideo.of(true, true, "SendRecv").sends());
        assertTrue(RemoteVideo.of(true, true, "SendOnly").sends());
        assertFalse(RemoteVideo.of(true, true, "RecvOnly").sends());
        assertFalse(RemoteVideo.of(true, true, "Inactive").sends());
    }

    @Test public void disabledVideoNeverSends() {
        assertFalse(RemoteVideo.of(true, false, "SendRecv").sends());
        assertFalse(RemoteVideo.of(true, false, "SendRecv").offersVideo());
    }

    @Test public void nullDirectionBecomesEmpty() {
        RemoteVideo snapshot = RemoteVideo.of(true, true, null);
        assertEquals("", snapshot.direction);
        assertFalse(snapshot.sends());
        assertTrue(snapshot.offersVideo());
    }

    /**
     * Chặn mẫu lỗi SIGSEGV: getRemoteParams() của Linphone giải phóng đối tượng trả về ở lần gọi trước.
     * Trong CallSession chỉ được gọi ở hai chỗ, mỗi chỗ đọc ngay một giá trị (remoteVideoOf, remoteHeader).
     */
    @Test public void remoteParamsAreReadOnlyInOnePlace() throws IOException {
        String source = readCallSession();
        int count = 0;
        for (String line : source.split("\n")) {
            String code = line.trim();
            if (code.startsWith("*") || code.startsWith("//") || code.startsWith("/*")) continue;
            if (code.contains("getRemoteParams()")) count++;
        }
        assertEquals("getRemoteParams() phải chỉ có ở remoteVideoOf và remoteHeader", 2, count);
    }

    private static String readCallSession() throws IOException {
        List<String> candidates = java.util.Arrays.asList(
                "src/main/java/vn/vietphuong/voip/CallSession.java",
                "app/src/main/java/vn/vietphuong/voip/CallSession.java");
        for (String path : candidates) {
            if (Files.exists(Paths.get(path))) {
                return new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8);
            }
        }
        throw new IOException("Không thấy CallSession.java");
    }
}
