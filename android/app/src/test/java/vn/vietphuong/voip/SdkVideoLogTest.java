package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SdkVideoLogTest {
    @Test
    public void nhanDungCacDongKhungKhoa() {
        assertEquals("RENDER_UNCHANGED", SdkVideoLog.classify("Stream updated, no need to restart based on media description changes."));
        assertEquals("SDP_CHANGED", SdkVideoLog.classify("Result stream description has changed: payloads"));
        assertEquals("SDP_CHANGED", SdkVideoLog.classify("Local stream description has changed: direction"));
        assertEquals("FIR_RX", SdkVideoLog.classify("Got RTCP FIR on video stream [1f] SSRC [3a] count 2, seq 4"));
        assertEquals("FIR_IGNORED", SdkVideoLog.classify("Ignoring RTCP FIR on SSRC [3a]. SSRC of video sender is [3b]"));
        assertEquals("PLI_RX", SdkVideoLog.classify("Got RTCP PLI on video stream [1f] SSRC [3a] count 1"));
        assertEquals("VFU_TX", SdkVideoLog.classify("Request SIP INFO FIR on CallSession [1f]"));
        assertEquals("VFU_TX", SdkVideoLog.classify("Request Full Intra Request on CallSession [1f]"));
        assertEquals("ENC_REQ", SdkVideoLog.classify("H26xEncoder: VFU requested"));
        assertEquals("ENC_IFRAME", SdkVideoLog.classify("H26xEncoder: requesting I-frame to the encoder."));
        assertEquals("KEYFRAME_WAIT", SdkVideoLog.classify("Decoder is waiting for key frame"));
    }

    @Test
    public void nhanXemTruocVaResize() {
        assertEquals("CAPTURE_VIEW", SdkVideoLog.classify("[Capture TextureView] Changing preview texture ratio"));
        assertEquals("RESIZE", SdkVideoLog.classify("Resizing camera video preview to: 640x480"));
        assertEquals("RESIZE", SdkVideoLog.classify("Camera video preview size changed: 640x480"));
    }

    @Test
    public void dongKhongLienQuanBiBoQua() {
        assertNull(SdkVideoLog.classify("Some unrelated SIP registration message"));
        assertNull(SdkVideoLog.classify(null));
    }

    @Test
    public void khongGhiChiTietCoDiaChiHayTaiKhoan() {
        assertNull(SdkVideoLog.safeDetail("Got RTCP PLI from user@example.test"));
        assertNull(SdkVideoLog.safeDetail("Request SIP INFO FIR to sip:101@host"));
        assertEquals("Got RTCP PLI on video stream", SdkVideoLog.safeDetail("Got RTCP PLI on video stream"));
    }

    @Test
    public void catChiTietDai() {
        String longLine = new String(new char[300]).replace('\0', 'a');
        assertEquals(120, SdkVideoLog.safeDetail(longLine).length());
    }
    @Test
    public void khungKhoaHinhDungCungLaChoKhungKhoa() {
        assertEquals("KEYFRAME_WAIT", SdkVideoLog.classify("MediaCodecDecoder: waiting for parameter sets."));
    }
    @Test
    public void chiDetailKhongChuaDiaChi() {
        assertNull(SdkVideoLog.safeDetail("peer 192.168.1.20 lost"));
        assertNull(SdkVideoLog.safeDetail("addr fe80::1234:5678 lost"));
        assertEquals("waiting for key frame", SdkVideoLog.safeDetail("waiting for key frame"));
    }

    @Test
    public void gioiHanSoDongMoiGiay() {
        SdkVideoLog.Budget b = new SdkVideoLog.Budget();
        int allowed = 0;
        for (int i = 0; i < 100; i++) if (b.take(5_000)) allowed++;
        assertEquals(SdkVideoLog.LINES_PER_SECOND, allowed);
        assertTrue(b.take(6_000));
    }
}
