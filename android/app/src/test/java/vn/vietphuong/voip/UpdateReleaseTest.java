package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class UpdateReleaseTest {
    @Test public void parsesContractName() {
        UpdateRelease release = UpdateRelease.parse("Call-Gia-Dinh-0.2.0-1012.apk");
        assertEquals("0.2.0", release.versionName);
        assertEquals(1012, release.versionCode);
        assertEquals("0.1.0-alpha.34", UpdateRelease.parse("Call-Gia-Dinh-0.1.0-alpha.34-34.apk").versionName);
    }

    @Test public void rejectsUnknownNames() {
        for (String name : new String[]{null, "", "app-debug.apk", "Call-Gia-Dinh-0.2.0.apk",
                "Call-Gia-Dinh-0.2.0-0.apk", "Call-Gia-Dinh-0.2.0-12.apk.sig",
                "Call-Gia-Dinh-../x-12.apk", "Call-Gia-Dinh-0.2.0-99999999999.apk"}) {
            assertNull(name, UpdateRelease.parse(name));
        }
    }

    @Test public void comparesByVersionCode() {
        UpdateRelease release = UpdateRelease.parse("Call-Gia-Dinh-0.2.0-1012.apk");
        assertTrue(release.newerThan(35));
        assertFalse(release.newerThan(1012));
        assertFalse(release.newerThan(1013));
    }

    @Test public void readsDigest() {
        String hex = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        assertEquals(hex, UpdateRelease.sha256("sha256:" + hex.toUpperCase(java.util.Locale.ROOT)));
        assertNull(UpdateRelease.sha256(null));
        assertNull(UpdateRelease.sha256("md5:abc"));
    }

    @Test public void allowsOnlyGithubHttps() {
        assertTrue(UpdateRelease.trustedUrl("https://github.com/a/b/releases/download/v1/x.apk"));
        assertTrue(UpdateRelease.trustedUrl("https://release-assets.githubusercontent.com/x?sig=a%3D"));
        assertFalse(UpdateRelease.trustedUrl("http://github.com/x"));
        assertFalse(UpdateRelease.trustedUrl("https://github.com.evil.example/x"));
        assertFalse(UpdateRelease.trustedUrl("https://user@github.com/x"));
        assertFalse(UpdateRelease.trustedUrl("https://evilgithubusercontent.com/x"));
        assertFalse(UpdateRelease.trustedUrl(null));
    }
}
