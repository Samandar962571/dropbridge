package io.dropbridge.app;

import org.junit.Test;
import java.util.Arrays;
import java.util.Collections;
import static org.junit.Assert.*;

public class AttachmentPolicyTest {
    @Test public void noAutomaticBroadcastWithoutExplicitSelection() {
        assertFalse(AutomaticSendPolicy.mayAutoSend(Collections.emptyList(),0,false));
        assertTrue(AutomaticSendPolicy.mayAutoSend(Collections.singletonList("a"),1,false));
        assertFalse(AutomaticSendPolicy.mayAutoSend(Collections.singletonList("a"),2,false));
        assertFalse(AutomaticSendPolicy.mayAutoSend(Arrays.asList("a","b"),2,false));
        assertTrue(AutomaticSendPolicy.mayAutoSend(Arrays.asList("a","b"),2,true));
    }
    @Test public void changingRecipientWhilePickerOpenStopsAutoSend() {
        assertTrue(AutomaticSendPolicy.sameTargets(Arrays.asList("a","b"),Arrays.asList("b","a")));
        assertFalse(AutomaticSendPolicy.sameTargets(Collections.singletonList("a"),Arrays.asList("a","b")));
        assertFalse(AutomaticSendPolicy.sameTargets(Collections.singletonList("a"),Collections.singletonList("b")));
        assertFalse(AutomaticSendPolicy.sameTargets(Collections.emptyList(),Collections.emptyList()));
    }
    @Test public void chatGrantIsPerSenderAndConversationAndClearedOnConnectionChange() {
        ChatSessionConsent one=new ChatSessionConsent(), otherPeer=new ChatSessionConsent();
        assertFalse(one.allows("direct"));assertFalse(one.allows("all"));
        one.allow("direct");
        assertTrue(one.allows("direct"));assertFalse(one.allows("all"));assertFalse(otherPeer.allows("direct"));
        one.allow("all");assertTrue(one.allows("all"));
        assertFalse(new ChatSessionConsent().allows("direct"));
        one.clear();assertFalse(one.allows("direct"));assertFalse(one.allows("all"));
    }
}
