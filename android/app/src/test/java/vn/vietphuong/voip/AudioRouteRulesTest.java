package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import vn.vietphuong.voip.AudioRouteRules.Kind;

public class AudioRouteRulesTest {
    // ----- Ưu tiên khi bắt đầu -----

    @Test
    public void taiNgheDayDuocChonTruocBluetoothVaLoa() {
        assertEquals(Kind.WIRED, AudioRouteRules.pickOnStart(true, true, false));
        assertEquals(Kind.WIRED, AudioRouteRules.pickOnStart(true, false, true));
    }

    @Test
    public void bluetoothTruocLoaKhiKhongCoDay() {
        assertEquals(Kind.BLUETOOTH, AudioRouteRules.pickOnStart(false, true, false));
        assertEquals(Kind.BLUETOOTH, AudioRouteRules.pickOnStart(false, true, true));
    }

    @Test
    public void khongTaiNgheThiLoaTrongHoacLoaNgoaiTheoCoHinh() {
        assertEquals(Kind.EARPIECE, AudioRouteRules.pickOnStart(false, false, false));
        assertEquals(Kind.SPEAKER, AudioRouteRules.pickOnStart(false, false, true));
    }

    // ----- Nối và ngắt giữa cuộc gọi -----

    @Test
    public void noiTaiNgheMoiThiChuyenDuNguoiDungDaChonNguonKhac() {
        assertEquals(Kind.BLUETOOTH, AudioRouteRules.onAttach(Kind.BLUETOOTH));
        assertEquals(Kind.WIRED, AudioRouteRules.onAttach(Kind.WIRED));
    }

    @Test
    public void noiLoaKhongLamDoiNguon() {
        assertEquals(Kind.NONE, AudioRouteRules.onAttach(Kind.SPEAKER));
        assertEquals(Kind.NONE, AudioRouteRules.onAttach(Kind.EARPIECE));
    }

    @Test
    public void ngatTaiNgheDangDungThiVeLoaTrongKhiThoai() {
        assertEquals(Kind.EARPIECE, AudioRouteRules.onDetach(Kind.WIRED, true, Kind.NONE, false));
    }

    @Test
    public void ngatTaiNgheDangDungThiVeLoaNgoaiKhiCoHinh() {
        assertEquals(Kind.SPEAKER, AudioRouteRules.onDetach(Kind.BLUETOOTH, true, Kind.NONE, true));
    }

    @Test
    public void ngatTaiNgheKhiDangDungLoaThiKhongDoi() {
        assertEquals(Kind.NONE, AudioRouteRules.onDetach(Kind.WIRED, false, Kind.NONE, false));
    }

    @Test
    public void ngatMotTaiNgheKhiConTaiNgheKhacThiChuyenSangDoNgay() {
        assertEquals(Kind.BLUETOOTH, AudioRouteRules.onDetach(Kind.WIRED, true, Kind.BLUETOOTH, false));
    }

    // ----- Bảng chọn và thất bại -----

    @Test
    public void coTaiNgheThiNutNguonMoBangChon() {
        assertTrue(AudioRouteRules.opensPicker(true));
        assertFalse(AudioRouteRules.opensPicker(false));
    }

    @Test
    public void chiCoNguonDungKhopMoiLaThanhCong() {
        assertTrue(AudioRouteRules.routeMatches(Kind.BLUETOOTH, Kind.BLUETOOTH));
        // SCO mở chậm: đã gọi nhưng nguồn thực tế vẫn là loa: chưa thành công.
        assertFalse(AudioRouteRules.routeMatches(Kind.BLUETOOTH, Kind.SPEAKER));
        assertFalse(AudioRouteRules.routeMatches(Kind.NONE, Kind.NONE));
    }

    @Test
    public void thuLaiCoGioiHanRoiVeNguonThayThe() {
        assertTrue(AudioRouteRules.mayRetry(1));
        assertTrue(AudioRouteRules.mayRetry(AudioRouteRules.MAX_TRIES - 1));
        assertFalse(AudioRouteRules.mayRetry(AudioRouteRules.MAX_TRIES));
        assertEquals(Kind.EARPIECE, AudioRouteRules.fallbackAfterFailure(false, true));
        assertEquals(Kind.SPEAKER, AudioRouteRules.fallbackAfterFailure(true, true));
    }

    @Test
    public void mayTinhNhuLaTaiNgheRutGiuaChung() {
        // Đang có hình: tai nghe ngắt thì về loa ngoài (không về loa trong).
        assertEquals(Kind.SPEAKER, AudioRouteRules.onDetach(Kind.WIRED, true, Kind.NONE, true));
        // Máy tính bảng không có loa trong: thoại cũng về loa ngoài, không báo lỗi.
        assertEquals(Kind.SPEAKER, AudioRouteRules.fallbackAfterFailure(false, false));
    }

    @Test
    public void thatBaiKhiKhongCoLoaTrongThiVeLoaNgoai() {
        assertEquals(Kind.SPEAKER, AudioRouteRules.fallbackAfterFailure(false, false));
        assertEquals(Kind.SPEAKER, AudioRouteRules.fallbackAfterFailure(true, false));
    }

    // ----- Phát hiện thiết bị mới, trạng thái chờ, lệch SIP, hủy chuỗi cũ -----

    @Test
    public void lanGoiDauLietKeThietBiCuThiBoQua() {
        assertFalse(AudioRouteRules.shouldReactTo(true));
        assertTrue(AudioRouteRules.shouldReactTo(false));
    }

    @Test
    public void chiTaiNgheMoiCoTrangThaiChoNoi() {
        assertTrue(AudioRouteRules.waitsForConnect(Kind.WIRED));
        assertTrue(AudioRouteRules.waitsForConnect(Kind.BLUETOOTH));
        assertFalse(AudioRouteRules.waitsForConnect(Kind.SPEAKER));
        assertFalse(AudioRouteRules.waitsForConnect(Kind.EARPIECE));
    }

    @Test
    public void lechSipChiSuaKhiKhongTheoChinhSachVaKhongKhop() {
        assertTrue(AudioRouteRules.sipNeedsFix(false, false));
        assertFalse(AudioRouteRules.sipNeedsFix(false, true));
        assertFalse(AudioRouteRules.sipNeedsFix(true, false));
    }

    @Test
    public void chuoiKiemTraCuBiHuyKhiCoLuaChonMoi() {
        assertTrue(AudioRouteRules.isCurrent(4, 4));
        assertFalse(AudioRouteRules.isCurrent(4, 5));
    }

    @Test
    public void thanhCongChiDuaTrenNguonThucTeTrungLoai() {
        // Android báo đúng loại (kể cả khác id thiết bị cùng loại) thì coi là thành công.
        assertTrue(AudioRouteRules.routeMatches(Kind.WIRED, Kind.WIRED));
        assertFalse(AudioRouteRules.routeMatches(Kind.WIRED, Kind.SPEAKER));
    }

    // ----- Nhãn -----

    @Test
    public void chuNganTheoNguonThat() {
        assertEquals("Bluetooth", AudioRouteRules.shortLabel(Kind.BLUETOOTH, false));
        assertEquals("Tai nghe", AudioRouteRules.shortLabel(Kind.WIRED, false));
        assertEquals("Loa ngoài", AudioRouteRules.shortLabel(Kind.SPEAKER, false));
        assertEquals("Loa trong", AudioRouteRules.shortLabel(Kind.EARPIECE, false));
        assertEquals("Đang kết nối…", AudioRouteRules.shortLabel(Kind.BLUETOOTH, true));
        assertEquals("Đang kết nối…", AudioRouteRules.shortLabel(Kind.WIRED, true));
    }

    @Test
    public void nhanDangKetNoiVaTenTaiNghe() {
        assertEquals("Đang kết nối Bluetooth…", AudioRouteRules.label(Kind.BLUETOOTH, true, "X"));
        assertEquals("Bluetooth · Tai nghe A", AudioRouteRules.label(Kind.BLUETOOTH, false, "Tai nghe A"));
        assertEquals("Loa ngoài", AudioRouteRules.label(Kind.SPEAKER, false, null));
        assertEquals("Loa trong", AudioRouteRules.label(Kind.EARPIECE, false, null));
    }
}
