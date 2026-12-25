package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class NoInternetTest {
    @Test public void validatedNetworkWithoutPortalHasInternet() {
        assertNull(ConnectionCheck.noInternet(true, false, true, false));
        assertNull(ConnectionCheck.noInternet(true, false, false, true));
    }

    @Test public void notValidatedCellularSaysCellular() {
        assertEquals(ConnectionCheck.Result.NO_INTERNET_CELLULAR,
                ConnectionCheck.noInternet(false, false, true, false));
    }

    @Test public void captivePortalOnWifiSaysWifi() {
        assertEquals(ConnectionCheck.Result.NO_INTERNET_WIFI,
                ConnectionCheck.noInternet(true, true, false, true));
    }

    @Test public void otherTransportsSayOther() {
        assertEquals(ConnectionCheck.Result.NO_INTERNET_OTHER,
                ConnectionCheck.noInternet(false, false, false, false));
    }

    @Test public void missingNetworkIsNoInternetOther() {
        assertEquals(ConnectionCheck.Result.NO_INTERNET_OTHER, ConnectionCheck.noInternetFor(null));
    }

    @Test public void okResultIsNeverRefined() {
        assertEquals(ConnectionCheck.Result.OK, ConnectionCheck.refineForNetwork(ConnectionCheck.Result.OK, null));
    }

    @Test public void failureWithoutCapabilitiesIsExplainedAsNoInternet() {
        assertEquals(ConnectionCheck.Result.NO_INTERNET_OTHER,
                ConnectionCheck.refineForNetwork(ConnectionCheck.Result.TLS, null));
    }

    @Test public void messagesAreVietnameseAndExact() {
        assertEquals("Mạng di động không có Internet. Kiểm tra gói data hoặc chuyển sang Wi-Fi.",
                ConnectionCheck.Result.NO_INTERNET_CELLULAR.message);
        assertEquals("Wi-Fi không có Internet. Kiểm tra mạng Wi-Fi hoặc chuyển sang mạng khác.",
                ConnectionCheck.Result.NO_INTERNET_WIFI.message);
    }

    @Test public void lanModeIsNotAffectedByTlsRefinement() {
        // LAN dùng hostInSubnets, không qua refineForNetwork: kết quả cũ không đổi.
        assertEquals(true, ConnectionCheck.hostInSubnets(
                new byte[]{(byte) 192, (byte) 168, 1, 10},
                new byte[][]{{(byte) 192, (byte) 168, 1, 2}},
                new int[]{24}));
    }
}
