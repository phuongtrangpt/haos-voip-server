package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class VideoCapTest {
    @Test
    public void giaiMaThongDiepHopLe() {
        VideoCapMessage.Cap cap = VideoCapMessage.decode(VideoCapMessage.encode(400, 480));
        assertEquals(400, cap.maxKbps);
        assertEquals(480, cap.maxHeight);
    }

    @Test
    public void loaiNoiDungDungChuanHoaVaKhongPhaiTextPlain() {
        assertEquals("application/vnd.callgiadinh.video+json", VideoCapMessage.CONTENT_TYPE);
        assertEquals("vnd.callgiadinh.video+json", VideoCapMessage.SUBTYPE);
    }

    @Test
    public void saiPhienBanBiBo() {
        assertNull(VideoCapMessage.decode("{\"v\":2,\"max_kbps\":400,\"max_height\":480}"));
    }

    @Test
    public void thieuTruongBiBo() {
        assertNull(VideoCapMessage.decode("{\"v\":1,\"max_kbps\":400}"));
        assertNull(VideoCapMessage.decode(null));
        assertNull(VideoCapMessage.decode("text/plain hello"));
    }

    @Test
    public void soNgoaiKhoangBiBo() {
        assertNull(VideoCapMessage.decode("{\"v\":1,\"max_kbps\":50,\"max_height\":480}"));
        assertNull(VideoCapMessage.decode("{\"v\":1,\"max_kbps\":4001,\"max_height\":480}"));
        assertNull(VideoCapMessage.decode("{\"v\":1,\"max_kbps\":400,\"max_height\":179}"));
        assertNull(VideoCapMessage.decode("{\"v\":1,\"max_kbps\":400,\"max_height\":1081}"));
        assertEquals(100, VideoCapMessage.decode("{\"v\":1,\"max_kbps\":100,\"max_height\":180}").maxKbps);
    }

    @Test
    public void anhXaTranNhanDuocSangMuc() {
        assertEquals(VideoQuality.Level.HIGH, VideoCapMessage.levelOf(new VideoCapMessage.Cap(1800, 720)));
        assertEquals(VideoQuality.Level.MID, VideoCapMessage.levelOf(new VideoCapMessage.Cap(600, 480)));
        assertEquals(VideoQuality.Level.LOW, VideoCapMessage.levelOf(new VideoCapMessage.Cap(200, 240)));
    }

    @Test
    public void tranVuaThapTuBanRa360PxLaVuaThapVaTuongThichBanCu() {
        // Bản mới gửi 360 px cho VỪA-THẤP; bản 1177 không biết mức này nên coi là THẤP (chỉ nhỏ hơn một chút).
        assertEquals(VideoQuality.Level.MID_LOW, VideoCapMessage.levelOf(new VideoCapMessage.Cap(300, 360)));
        VideoCapMessage.Cap cap = VideoCapMessage.decode(VideoCapMessage.encode(300, 360));
        assertEquals(360, cap.maxHeight);
        assertEquals(300, cap.maxKbps);
    }
}
