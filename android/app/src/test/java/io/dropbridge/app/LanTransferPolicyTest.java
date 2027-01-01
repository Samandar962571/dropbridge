package io.dropbridge.app;
import org.junit.Test;
import static org.junit.Assert.*;
public class LanTransferPolicyTest {
    @Test public void onlyNativeLanWithinBothLimits() {
        assertTrue(LanTransferPolicy.preferRelay(true, 434L*1024*1024, 1024L*1024*1024, 1024L*1024*1024));
        assertFalse(LanTransferPolicy.preferRelay(true, 1024L*1024*1024+1, 1024L*1024*1024, Long.MAX_VALUE));
        assertTrue(LanTransferPolicy.preferRelay(true, 128, 256, 200));
        assertTrue(LanTransferPolicy.preferRelay(true, 200, 256, 200));
        assertFalse(LanTransferPolicy.preferRelay(true, 201, 256, 200));
        assertFalse(LanTransferPolicy.preferRelay(false, 1, 256, 256));
        assertFalse(LanTransferPolicy.preferRelay(true, -1, 256, 256));
        assertFalse(LanTransferPolicy.preferRelay(true, 1, 0, 256));
    }
}
