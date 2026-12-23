package vn.vietphuong.voip;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ConnectionCheckTest {
    private static byte[] ip(int a, int b, int c, int d) {
        return new byte[]{(byte) a, (byte) b, (byte) c, (byte) d};
    }

    @Test public void sameSubnetMatchesWithinPrefix() {
        assertTrue(ConnectionCheck.sameSubnet(ip(192, 168, 1, 50), ip(192, 168, 1, 1), 24));
        assertTrue(ConnectionCheck.sameSubnet(ip(192, 168, 1, 200), ip(192, 168, 1, 1), 24));
    }

    @Test public void sameSubnetRejectsOtherNetwork() {
        assertFalse(ConnectionCheck.sameSubnet(ip(192, 168, 0, 10), ip(192, 168, 1, 50), 24));
        assertFalse(ConnectionCheck.sameSubnet(ip(10, 0, 0, 2), ip(192, 168, 1, 50), 8));
    }

    @Test public void sameSubnetHandlesNonByteAlignedPrefix() {
        // 192.168.1.0/25 chứa .1..126; .200 nằm ở nửa còn lại (/25 khác).
        assertTrue(ConnectionCheck.sameSubnet(ip(192, 168, 1, 100), ip(192, 168, 1, 1), 25));
        assertFalse(ConnectionCheck.sameSubnet(ip(192, 168, 1, 200), ip(192, 168, 1, 1), 25));
        // /23 gộp 192.168.0.x và 192.168.1.x.
        assertTrue(ConnectionCheck.sameSubnet(ip(192, 168, 0, 10), ip(192, 168, 1, 1), 23));
        assertFalse(ConnectionCheck.sameSubnet(ip(192, 168, 2, 10), ip(192, 168, 1, 1), 23));
    }

    @Test public void sameSubnetEdgePrefixes() {
        assertTrue(ConnectionCheck.sameSubnet(ip(1, 2, 3, 4), ip(9, 9, 9, 9), 0));
        assertTrue(ConnectionCheck.sameSubnet(ip(1, 2, 3, 4), ip(1, 2, 3, 4), 32));
        assertFalse(ConnectionCheck.sameSubnet(ip(1, 2, 3, 4), ip(1, 2, 3, 5), 32));
    }

    @Test public void sameSubnetRejectsInvalidInput() {
        assertFalse(ConnectionCheck.sameSubnet(ip(1, 2, 3, 4), ip(1, 2, 3, 4), -1));
        assertFalse(ConnectionCheck.sameSubnet(ip(1, 2, 3, 4), ip(1, 2, 3, 4), 33));
        assertFalse(ConnectionCheck.sameSubnet(ip(1, 2, 3, 4), new byte[]{1, 2, 3}, 24));
        assertFalse(ConnectionCheck.sameSubnet(null, ip(1, 2, 3, 4), 24));
    }

    @Test public void hostInAnySubnetOfPhone() {
        byte[][] phone = {ip(10, 0, 0, 20), ip(192, 168, 1, 20)};
        int[] prefixes = {24, 24};
        assertTrue(ConnectionCheck.hostInSubnets(ip(192, 168, 1, 1), phone, prefixes));
        assertFalse(ConnectionCheck.hostInSubnets(ip(192, 168, 2, 1), phone, prefixes));
        assertFalse(ConnectionCheck.hostInSubnets(ip(192, 168, 1, 1), new byte[0][], new int[0]));
        assertFalse(ConnectionCheck.hostInSubnets(ip(192, 168, 1, 1), phone, new int[]{24}));
    }

    @Test public void parseIPv4AcceptsOnlyNumericDottedAddress() {
        assertArrayEquals(ip(192, 168, 1, 1), ConnectionCheck.parseIPv4("192.168.1.1"));
        assertArrayEquals(ip(255, 255, 255, 255), ConnectionCheck.parseIPv4("255.255.255.255"));
        assertNull(ConnectionCheck.parseIPv4("256.1.1.1"));
        assertNull(ConnectionCheck.parseIPv4("voip.example.com"));
        assertNull(ConnectionCheck.parseIPv4("192.168.1"));
        assertNull(ConnectionCheck.parseIPv4(null));
    }

    @Test public void resultMessagesMatchUserFacingText() {
        assertTrue(ConnectionCheck.Result.DNS.message.startsWith("Không phân giải được tên miền tổng đài."));
        assertTrue(ConnectionCheck.Result.SUBNET.message.startsWith("Điện thoại không cùng mạng với tổng đài."));
        assertTrue(ConnectionCheck.Result.TIMEOUT.message.equals("Hết thời gian chờ. Kiểm tra mạng và gọi lại."));
    }
}
