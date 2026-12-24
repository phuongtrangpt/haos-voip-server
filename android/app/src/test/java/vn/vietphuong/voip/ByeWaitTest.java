package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class ByeWaitTest {
    /** End đặt ngay khi gửi BYE: không phải xác nhận, phải tiếp tục chờ. */
    @Test
    public void endKhongLaXacNhan() {
        assertEquals(ByeWait.Step.WAIT, ByeWait.onEvent(ByeWait.Event.ENDED, 0, false));
        assertEquals(ByeWait.Step.WAIT, ByeWait.onEvent(ByeWait.Event.ENDED, 200, false));
    }

    @Test
    public void releasedKemMa200LaXacNhan() {
        assertEquals(ByeWait.Step.CONFIRMED, ByeWait.onEvent(ByeWait.Event.RELEASED, 200, false));
    }

    /** Kết thúc bình thường (sip=0, không lỗi I/O): nhãn BYE_RELEASED, không phải lỗi. */
    @Test
    public void releasedThuongKhongMaLaBYEReleased() {
        assertEquals(ByeWait.Step.RELEASED, ByeWait.onEvent(ByeWait.Event.RELEASED, 0, false));
    }

    @Test
    public void releasedKem408LaKhongXacNhan() {
        assertEquals(ByeWait.Step.UNCONFIRMED, ByeWait.onEvent(ByeWait.Event.RELEASED, 408, false));
    }

    @Test
    public void releasedKem503LaKhongXacNhan() {
        assertEquals(ByeWait.Step.UNCONFIRMED, ByeWait.onEvent(ByeWait.Event.RELEASED, 503, false));
    }

    @Test
    public void releasedLoiIoLaKhongXacNhanDuMa200() {
        assertEquals(ByeWait.Step.UNCONFIRMED, ByeWait.onEvent(ByeWait.Event.RELEASED, 200, true));
    }

    @Test
    public void errorLaKhongXacNhan() {
        assertEquals(ByeWait.Step.UNCONFIRMED, ByeWait.onEvent(ByeWait.Event.ERROR, 0, false));
        assertEquals(ByeWait.Step.UNCONFIRMED, ByeWait.onEvent(ByeWait.Event.ERROR, 200, false));
    }

    @Test
    public void hetGioLaKhongXacNhan() {
        assertEquals(ByeWait.Step.UNCONFIRMED, ByeWait.onTimeout());
    }

    /** Core đã Released trước khi chờ: dùng cùng quy tắc với sự kiện Released. */
    @Test
    public void daReleasedTruocKhiChoThiDungQuyTacNhu() {
        assertEquals(ByeWait.Step.CONFIRMED, ByeWait.onAlreadyReleased(200, false));
        assertEquals(ByeWait.Step.UNCONFIRMED, ByeWait.onAlreadyReleased(408, false));
        assertEquals(ByeWait.Step.RELEASED, ByeWait.onAlreadyReleased(0, false));
    }
}
