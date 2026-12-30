package io.dropbridge.app;

import org.junit.Test;
import static org.junit.Assert.*;

public class ClipboardPolicyTest {
    @Test public void explicitWordConsentAndOrdinaryText() {
        assertFalse(ClipboardPolicy.safe("hello",false));
        assertTrue(ClipboardPolicy.safe("hello",true));
        assertTrue(ClipboardPolicy.safe("hello world",false));
        assertTrue(ClipboardPolicy.safe("https://example.com/article",false));
        assertFalse(ClipboardPolicy.safe("https://example.com/?private=1",true));
    }
    @Test public void likelySecretsAreFiltered() {
        assertFalse(ClipboardPolicy.safe("123456",true));
        assertFalse(ClipboardPolicy.safe("my password is banana",true));
        assertFalse(ClipboardPolicy.safe("Authorization Bearer abcd",true));
        assertFalse(ClipboardPolicy.safe("aBcDeFg_HiJkLmNoPqRsTuVwXyZ",true));
        assertFalse(ClipboardPolicy.safe("eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjMifQ.signature",true));
        assertFalse(ClipboardPolicy.safe("https://dropbridge-6oq8.onrender.com/#join=example",true));
    }
}
