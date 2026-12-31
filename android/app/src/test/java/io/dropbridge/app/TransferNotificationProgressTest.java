package io.dropbridge.app;

import org.junit.Test;
import static org.junit.Assert.*;

public class TransferNotificationProgressTest {
    @Test public void percentIsSafeAndBounded(){
        assertEquals(0,RoomForegroundService.percent(0,0));
        assertEquals(0,RoomForegroundService.percent(-1,100));
        assertEquals(50,RoomForegroundService.percent(2L*1024*1024,4L*1024*1024));
        assertEquals(100,RoomForegroundService.percent(Long.MAX_VALUE,100));
        assertEquals(100,RoomForegroundService.percent(Long.MAX_VALUE,Long.MAX_VALUE));
    }
}
