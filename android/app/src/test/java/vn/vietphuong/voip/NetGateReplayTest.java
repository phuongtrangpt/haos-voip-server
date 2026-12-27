package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Cổng chung không kết thúc vì mạng khi gói tiếng còn tới, và nhãn log quyết định của SDK.
 * Chuỗi thật: bản thử 4 (01:12, kẹt 21 giây có tiếng) và bản thử 5 (01:27:12.850 NET_RECOVER_GIVEUP, tiếng ~50 gói/giây).
 */
public class NetGateReplayTest {

    @Test
    public void khongKetThucKhiTiengVanTuiBanThu4() {
        CallWatch w = new CallWatch();
        long packets = 4139;
        for (long t = 0; t <= 52_000; t += 500) {
            packets += 25; // 50 gói/giây, mẫu 500 ms (vòng 16)
            w.onAudio(t, packets, true);
        }
        // 01:12:52,223 (log cũ): LINK_WATCH end reason=stuck đã cắt cuộc gọi đang có tiếng.
        assertFalse(CallWatch.mayEndForNetwork(52_223, w.lastAudioGrowAt()));
    }

    @Test
    public void khongKetThucKhiGiveUpLucTiengDangChay() {
        CallWatch w = new CallWatch();
        long packets = 1252;
        // Bản thử 5: tiếng tăng đều ~50 gói/giây; NET_RECOVER_GIVEUP lúc 01:27:12,850.
        for (long t = 0; t <= 60_000; t += 500) {
            packets += 25; // 50 gói/giây, mẫu 500 ms (vòng 16)
            w.onAudio(t, packets, true);
        }
        assertFalse(CallWatch.mayEndForNetwork(60_000 + 850, w.lastAudioGrowAt()));
    }

    @Test
    public void choPhepKetThucKhiTiengThatSuDung() {
        CallWatch w = new CallWatch();
        long packets = 100;
        // Vòng 16: mẫu 500 ms, tiếng thưa (1 gói mỗi mẫu) đến 30 giây rồi dừng: mốc tiếng nằm sau 25 giây; cổng mở sau 6 giây.
        for (long t = 0; t <= 30_000; t += 500) {
            packets += 1;
            w.onAudio(t, packets, true);
        }
        long lastGrow = w.lastAudioGrowAt();
        assertTrue("mốc=" + lastGrow, lastGrow >= 25_000 && lastGrow <= 32_000);
        assertFalse(CallWatch.mayEndForNetwork(lastGrow + 5_000, lastGrow));
        assertTrue(CallWatch.mayEndForNetwork(lastGrow + 6_000, lastGrow));
    }

    @Test
    public void chuaTungThayTiengThiChoPhepKetThuc() {
        assertEquals(true, CallWatch.mayEndForNetwork(10_000, -1));
    }

    @Test
    public void nhanQuyetDinhMangVaHopThoai() {
        assertEquals("NET_REACH", SdkVideoLog.classify("SIP network reachability state is now [UP]"));
        assertEquals("NET_REACH", SdkVideoLog.classify("Media network reachability state is now [DOWN]"));
        assertEquals("REPAIR_REINVITE", SdkVideoLog.classify(
                "CallSession is going to be updated (reINVITE) in order to recover from lost connectivity"));
        assertEquals("CANCEL_INVITE", SdkVideoLog.classify("Cancelling INVITE request from [sip:101@host] to [sip:103@host]"));
        assertEquals("CANCEL_NONE", SdkVideoLog.classify("There is no transaction to cancel"));
        assertEquals("UPDATE_BLOCKED", SdkVideoLog.classify(
                "Unable to send reINVITE or UPDATE request right now because call needs to execute"));
        assertEquals("SDK_STATE", SdkVideoLog.classify("Updating call"));
    }

    @Test
    public void chiTietKhongGhiDiaChiVaNhanVanGiuNguyen() {
        // Có sip: hoặc địa chỉ thì không ghi chi tiết, nhưng nhãn vẫn có (để đếm được).
        String withSip = "Cancelling INVITE request from [sip:101@192.168.1.5] to [sip:103@host]";
        assertEquals("CANCEL_INVITE", SdkVideoLog.classify(withSip));
        assertEquals(null, SdkVideoLog.safeDetail(withSip));
        assertEquals("SIP network reachability state is now [UP]",
                SdkVideoLog.safeDetail("SIP network reachability state is now [UP]"));
    }

    @Test
    public void nhanQuyetDinhKhongBiNganSach() {
        assertTrue(SdkVideoLog.isDecision("NET_REACH"));
        assertTrue(SdkVideoLog.isDecision("REPAIR_REINVITE"));
        assertFalse(SdkVideoLog.isDecision("FIR_RX"));
    }
}
