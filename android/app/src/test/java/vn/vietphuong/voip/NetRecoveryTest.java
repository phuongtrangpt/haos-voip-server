package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class NetRecoveryTest {
    private static final long T = 1_000;

    @Test
    public void dangKyMotLanKhiMangSanSangVaKhongLapLai() {
        NetRecovery r = new NetRecovery();
        r.onSwitch(T);
        assertEquals(NetRecovery.Step.NONE, r.next(T + 500, true, false, true, true));
        r.onValidated();
        assertEquals(NetRecovery.Step.REGISTER, r.next(T + 600, true, false, true, true));
        // Không có thất bại mới thì không đăng ký lại: không còn vòng 2 giây gọi refreshRegisters.
        for (long t = T + 700; t < T + 10_000; t += 500) {
            assertEquals(NetRecovery.Step.NONE, r.next(t, true, false, true, true));
        }
        assertEquals(1, r.registers());
    }

    @Test
    public void khongCoCoValidatedThiDangKySauHaiGiay() {
        NetRecovery r = new NetRecovery();
        r.onSwitch(T);
        assertEquals(NetRecovery.Step.NONE, r.next(T + NetRecovery.VALIDATED_WAIT_MS - 1, true, false, true, true));
        assertEquals(NetRecovery.Step.REGISTER, r.next(T + NetRecovery.VALIDATED_WAIT_MS, true, false, true, true));
    }

    @Test
    public void thatBaiThiThuLaiSauMotGiayVaToiDaBonLan() {
        NetRecovery r = new NetRecovery();
        r.onSwitch(T);
        r.onValidated();
        assertEquals(NetRecovery.Step.REGISTER, r.next(T, true, false, true, true));
        long t = T;
        for (int i = 2; i <= NetRecovery.MAX_REGISTER; i++) {
            t += 100;
            r.onRegistration(t, NetRecovery.Reg.FAILED);
            assertEquals(NetRecovery.Step.NONE, r.next(t + NetRecovery.RETRY_MS - 1, true, false, true, true));
            t += NetRecovery.RETRY_MS;
            assertEquals(NetRecovery.Step.REGISTER, r.next(t, true, false, true, true));
        }
        assertEquals(NetRecovery.MAX_REGISTER, r.registers());
        // Hết số lần: không đăng ký thêm; chờ đến mốc tối đa thì kết thúc.
        t += 100;
        r.onRegistration(t, NetRecovery.Reg.FAILED);
        assertEquals(NetRecovery.Step.NONE, r.next(t + NetRecovery.RETRY_MS, true, false, true, true));
        assertEquals(NetRecovery.Step.GIVE_UP, r.next(T + NetRecovery.GIVE_UP_MS, true, false, true, true));
    }

    @Test
    public void khongDangKyKhiMangKhongChoPhep() {
        // LAN trên 4G/5G: SIP không được đi qua di động.
        NetRecovery r = new NetRecovery();
        r.onSwitch(T);
        r.onValidated();
        assertEquals(NetRecovery.Step.NONE, r.next(T + 5_000, false, false, true, true));
        assertTrue(r.active());
    }

    @Test
    public void taiDangKyOkRoiApDungHinhMotLan() {
        NetRecovery r = new NetRecovery();
        r.onSwitch(T);
        r.onValidated();
        assertEquals(NetRecovery.Step.REGISTER, r.next(T, true, false, true, true));
        r.onRegistration(T + 800, NetRecovery.Reg.OK);
        assertEquals(NetRecovery.Step.REAPPLY, r.next(T + 900, true, false, true, true));
        assertFalse(r.active());
        assertEquals(NetRecovery.Step.NONE, r.next(T + 1_000, true, false, true, true));
    }

    @Test
    public void khongGuiReApplyTruocKhiDangKyOk() {
        NetRecovery r = new NetRecovery();
        r.onSwitch(T);
        r.onValidated();
        // Luồng đang chạy nhưng chưa đăng ký Ok trên mạng mới: không được gửi re-INVITE.
        assertEquals(NetRecovery.Step.REGISTER, r.next(T, true, false, true, true));
        assertEquals(NetRecovery.Step.NONE, r.next(T + 100, true, false, true, true));
    }

    @Test
    public void suuUpdatingSauOkCoLogRoiKetThucSauBaMuoiGiay() {
        NetRecovery r = new NetRecovery();
        r.onSwitch(T);
        r.onValidated();
        r.onRegistration(T + 500, NetRecovery.Reg.OK);
        long ok = T + 500;
        assertEquals(NetRecovery.Step.NONE, r.next(ok + NetRecovery.STUCK_WAIT_MS - 1, true, true, false, true));
        assertEquals(NetRecovery.Step.STUCK, r.next(ok + NetRecovery.STUCK_WAIT_MS, true, true, false, true));
        // Ghi log một lần, không lặp.
        assertEquals(NetRecovery.Step.NONE, r.next(ok + 15_000, true, true, false, true));
        assertEquals(NetRecovery.Step.GIVE_UP, r.next(ok + NetRecovery.STUCK_GIVEUP_MS, true, true, false, true));
        assertFalse(r.active());
    }

    @Test
    public void khongDangKyDuocThiKetThucSauBonMuoiGiay() {
        NetRecovery r = new NetRecovery();
        r.onSwitch(T);
        r.onValidated();
        assertEquals(NetRecovery.Step.REGISTER, r.next(T, true, false, true, true));
        assertEquals(NetRecovery.Step.NONE, r.next(T + NetRecovery.GIVE_UP_MS - 1, true, false, true, true));
        assertEquals(NetRecovery.Step.GIVE_UP, r.next(T + NetRecovery.GIVE_UP_MS, true, false, true, true));
    }

    @Test
    public void khongDangTalkingThiXongLuon() {
        NetRecovery r = new NetRecovery();
        r.onSwitch(T);
        r.onRegistration(T + 100, NetRecovery.Reg.OK);
        assertEquals(NetRecovery.Step.NONE, r.next(T + 200, true, false, false, false));
        assertFalse(r.active());
    }

    @Test
    public void okTruocDoiMangKhongTinh() {
        NetRecovery r = new NetRecovery();
        r.onRegistration(T, NetRecovery.Reg.OK);
        r.onSwitch(T + 100);
        r.onValidated();
        // Ok cũ trước khi đổi mạng không được coi là đã nối lại trên mạng mới.
        assertEquals(NetRecovery.Step.REGISTER, r.next(T + 200, true, false, true, true));
    }
}
