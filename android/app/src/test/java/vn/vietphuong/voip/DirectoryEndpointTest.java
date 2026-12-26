package vn.vietphuong.voip;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DirectoryEndpointTest {
    @Test public void httpsIsAllowedForAnyHost() {
        assertTrue(DirectorySync.validEndpoint("https://danhba.example.com"));
        assertTrue(DirectorySync.validEndpoint("https://danhba.example.com/"));
        assertTrue(DirectorySync.validEndpoint("https://203.0.113.5:8443"));
    }

    @Test public void httpIsAllowedOnlyForPrivateNumericAddress() {
        assertTrue(DirectorySync.validEndpoint("http://192.168.1.10:8100"));
        assertTrue(DirectorySync.validEndpoint("http://10.0.0.5"));
        assertTrue(DirectorySync.validEndpoint("http://172.16.4.2:8100/"));
        assertFalse(DirectorySync.validEndpoint("http://203.0.113.5:8100"));
        assertFalse(DirectorySync.validEndpoint("http://8.8.8.8"));
        assertFalse(DirectorySync.validEndpoint("http://danhba.local:8100"));
        assertFalse(DirectorySync.validEndpoint("http://danhba.example.com"));
        assertFalse(DirectorySync.validEndpoint("http://[::1]:8100"));
    }

    @Test public void rejectsOtherSchemesAndShapes() {
        assertFalse(DirectorySync.validEndpoint(null));
        assertFalse(DirectorySync.validEndpoint(""));
        assertFalse(DirectorySync.validEndpoint("ftp://192.168.1.10"));
        assertFalse(DirectorySync.validEndpoint("file:///sdcard/x"));
        assertFalse(DirectorySync.validEndpoint("https://"));
        assertFalse(DirectorySync.validEndpoint("https://danhba.example.com/v1"));
        assertFalse(DirectorySync.validEndpoint("https://user:pw@danhba.example.com"));
        assertFalse(DirectorySync.validEndpoint("https://danhba.example.com?x=1"));
        assertFalse(DirectorySync.validEndpoint("https://danhba.example.com#x"));
        assertFalse(DirectorySync.validEndpoint("http://192.168.1.10:8100/v1"));
    }
}
