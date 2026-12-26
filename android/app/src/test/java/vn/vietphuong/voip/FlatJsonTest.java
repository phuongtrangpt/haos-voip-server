package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Map;
import org.junit.Test;

public class FlatJsonTest {
    @Test public void readsStringsBooleansAndIntegers() {
        Map<String, Object> values = FlatJson.parse(" { \"v\" : 1, \"tls\":false, \"host\":\"a.b\" } ");
        assertEquals(1, values.get("v"));
        assertEquals(Boolean.FALSE, values.get("tls"));
        assertEquals("a.b", values.get("host"));
        assertEquals(3, values.size());
        assertTrue(FlatJson.parse("{}").isEmpty());
    }

    @Test public void decodesEscapesAndUnicode() {
        Map<String, Object> values = FlatJson.parse("{\"body\":\"Ch\\u00e0o \\\"x\\\"\\n\\/\"}");
        assertEquals("Chào \"x\"\n/", values.get("body"));
        assertEquals("Chào", FlatJson.parse("{\"b\":\"Chào\"}").get("b"));
    }

    @Test public void rejectsMalformedInput() {
        String[] broken = {
            "", "[]", "{", "{\"a\"}", "{\"a\":}", "{\"a\":1,}", "{\"a\":1} x", "{\"a\":\"x}",
            "{\"a\":\"\\q\"}", "{\"a\":\"\\u12G4\"}", "{\"a\":01}", "{\"a\":1234567890}", "{\"a\":null}",
            "{\"a\":{\"b\":\"c\"}}", "{\"a\":1,\"a\":2}", "{\"a\":\"tab\there\"}", "{\"a\":-}",
        };
        for (String text : broken) {
            try {
                FlatJson.parse(text);
                fail("Phải từ chối: " + text);
            } catch (IllegalArgumentException expected) {
                // Đúng: sai dạng thì ném IllegalArgumentException.
            }
        }
        try {
            FlatJson.parse(null);
            fail("null phải bị từ chối");
        } catch (IllegalArgumentException expected) {
            // Đúng.
        }
    }
}
