package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import org.junit.Test;

public class SipRegistrationDiagnosticsTest {
    @Test public void identifiesDnsAndTlsWithoutExposingEndpoint() {
        assertEquals("dns_start", classify("channel [0x42]: starting resolution of private.example"));
        assertEquals("transport_connect_start family=ipv4", classify("Trying to connect to [TLS://192.0.2.10:5061]"));
        assertEquals("tls_handshake_start",
                classify("Channel [0x42]: Connected at TCP level, now doing TLS handshake with cname=private.example"));
        assertEquals("tls_handshake_done",
                classify("Channel [0x42]: SSL handshake finished, SSL version is [TLSv1.3]"));
    }

    @Test public void capturesDnsOverrideAndAddressFamiliesWithoutExposingIp() {
        assertEquals("dns_override_active", classify("resolver: using application supplied dns server list."));
        assertEquals("dns_waiting_for_aaaa A=received",
                classify("resolver[0x42]: starting aaaa timeout since A response is received."));
        assertEquals("dns_address_result family=ipv4", classify("private.example resolved to 192.0.2.10"));
        assertEquals("dns_address_result family=ipv6", classify("private.example resolved to 2001:db8::10"));
        assertEquals("transport_connect_start family=ipv6",
                classify("Trying to connect to [TLS://[2001:db8::10]:5061]"));
        assertEquals("transport_connect_start family=ipv6",
                classify("Trying to connect to [TLS://2001:db8::10:5061]"));
        assertEquals("transport_connect_start family=ipv4",
                classify("Trying to connect to [TLS://[::ffff:192.0.2.10]:5061]"));
    }

    @Test public void registerOutputOmitsUriAndAuthorizationValue() {
        String start = "channel [0x42]: message sent to [TLS://private.example:5061], size: [250] bytes\n"
                + "REGISTER sip:private.example SIP/2.0\r\nCall-ID: c123@host\r\nCSeq: 20 REGISTER\r\n";
        assertEquals("register_sent auth=no registerId=c123@host", classify(start + "\r\n"));
        assertEquals("register_sent auth=yes registerId=c123@host",
                classify(start + "Authorization: Digest username=\"secret\", response=\"secret\"\r\n\r\n"));
    }

    @Test public void correlatesOnlyResponsesToRegister() {
        String start = "channel [0x42]: received [200] new bytes from [TLS://private.example:5061]:\n";
        assertEquals("register_response status=401 registerId=c123",
                classify(start + "SIP/2.0 401 Unauthorized\r\nCall-ID: c123\r\nCSeq: 20 REGISTER\r\n\r\n"));
        assertEquals("register_response status=200 registerId=c123",
                classify(start + "SIP/2.0 200 OK\r\nCall-ID: c123\r\nCSeq: 21 REGISTER\r\n\r\n"));
        assertNull(classify(start + "SIP/2.0 200 OK\r\nCSeq: 21 INVITE\r\n\r\n"));
        assertNull(classify(start + "SIP/2.0 200 OK\r\nContent-Length: 19\r\n\r\nCSeq: 21 REGISTER\r\n"));
    }

    private static String classify(String text) {
        return SipRegistrationDiagnostics.registrationEvent(text);
    }
}
