package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Che dòng SDK cho cửa sổ CGDSdk (bản .thu): địa chỉ, URI, miền, tài khoản và bí mật không được lọt ra logcat,
 * nhưng vẫn giữ phương thức SIP và mã phản hồi để đối chiếu thời điểm.
 */
public class SdkRedactTest {

    @Test
    public void anUriDiaChiVaGiuPhuongThuc() {
        String r = SdkVideoLog.redact("Sending [INVITE] request to sip:alice@192.168.1.5:5061 via 10.0.0.1");
        assertTrue(r.contains("INVITE"));
        assertTrue(r.contains("[ẩn]"));
        assertFalse(r.contains("alice"));
        assertFalse(r.contains("192.168"));
        assertFalse(r.contains("10.0.0.1"));
        assertFalse(r.contains("@"));
        assertFalse(r.contains("sip:"));
    }

    @Test
    public void giuMaPhanHoiVaAnMien() {
        String r = SdkVideoLog.redact("Received 200 OK for UPDATE from sips:101@voip.example.org");
        assertTrue(r.contains("UPDATE"));
        assertTrue(r.contains("code=200"));
        assertFalse(r.contains("example"));
        assertFalse(r.contains("101"));
        assertFalse(r.contains("@"));
    }

    @Test
    public void dongXacThucKhongLoBiMatVaGiuPhuongThucVaMa() {
        String r = SdkVideoLog.redact("Received 401 for REGISTER, nonce=abc123 username=bob password=hunter2");
        assertTrue(r.contains("REGISTER"));
        assertTrue(r.contains("code=401"));
        assertFalse(r.contains("abc123"));
        assertFalse(r.contains("bob"));
        assertFalse(r.contains("hunter2"));
        assertFalse(r.contains("nonce"));
        assertFalse(r.contains("password"));
    }

    @Test
    public void diaChiIPv6BiAn() {
        String r = SdkVideoLog.redact("Connecting to [2001:db8::1]:5060");
        assertFalse(r.contains("2001"));
        assertTrue(r.contains("[ẩn]"));
    }

    @Test
    public void dongBiGioiHanDoDai() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 500; i++) sb.append('a');
        assertEquals(SdkVideoLog.REDACT_MAX, SdkVideoLog.redact(sb.toString()).length());
    }

    @Test
    public void nullVaoTraNull() {
        assertNull(SdkVideoLog.redact(null));
    }
}
