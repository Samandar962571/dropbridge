package io.dropbridge.app;

import org.junit.Test;
import static org.junit.Assert.*;

public class TossThemeTest {
    @Test public void migrationPreservesOldLightAndDark(){
        assertEquals("light",TossTheme.of(null,false).id);
        assertEquals("dark",TossTheme.of(null,true).id);
        assertEquals("dark",TossTheme.of("invalid",true).id);
        assertEquals("mint",TossTheme.of("mint",true).id);
        assertFalse(TossTheme.of("mint",true).dark);
    }
    @Test public void exactApprovedPalettes(){
        int[][] expected={
            {0xfffff7d6,0xff111111,0xffffffff,0xff7cd4ff,0xffff9bbb,0xffb8f27c,0xffffd43b},
            {0xff191622,0xfffff7d6,0xff2a2538,0xff7cd4ff,0xffff9bbb,0xffb8f27c,0xffffd43b},
            {0xffe8eaff,0xff151b4d,0xffffffff,0xffaab4ff,0xffc9b6ff,0xffa5e8e0,0xffffe08a},
            {0xffe6faf0,0xff111111,0xffffffff,0xff9be7d8,0xffffc2b4,0xffc6f28f,0xfffff08a},
            {0xffffe9dc,0xff111111,0xffffffff,0xffffb37a,0xffff8fa3,0xffffd97a,0xffd9b8ff},
            {0xfff4f4f4,0xff111111,0xffffffff,0xffdddddd,0xffbbbbbb,0xffe9e9e9,0xffffffff}
        };
        assertEquals(6,TossTheme.NAMES.length);
        for(int i=0;i<6;i++){
            TossTheme t=TossTheme.of(TossTheme.IDS[i],false);
            assertArrayEquals(expected[i],new int[]{t.background,t.text,t.paper,t.a,t.b,t.c,t.d});
            assertTrue(contrast(t.text,t.background)>4.5);
            assertTrue(contrast(t.text,t.paper)>4.5);
            for(int color:new int[]{t.a,t.b,t.c,t.d})assertTrue(contrast(t.ink,color)>4.5);
        }
    }
    @Test public void darkRimDistinguishesCardAndShadow(){
        TossTheme t=TossTheme.of("dark",false);
        assertTrue(contrast(t.edge,t.paper)>=3);
        assertTrue(contrast(t.edge,t.background)>=3);
        assertTrue(contrast(t.edge,t.shadow)>=3);
    }
    private static double contrast(int a,int b){
        double x=lum(a),y=lum(b);return (Math.max(x,y)+.05)/(Math.min(x,y)+.05);
    }
    private static double lum(int color){
        return .2126*channel((color>>16)&255)+.7152*channel((color>>8)&255)+.0722*channel(color&255);
    }
    private static double channel(int n){double x=n/255d;return x<=.04045?x/12.92:Math.pow((x+.055)/1.055,2.4);}
}
