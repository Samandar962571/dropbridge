package io.dropbridge.app;
import org.junit.Test;
import java.io.*;
import java.util.*;
import java.util.zip.ZipInputStream;
import static org.junit.Assert.*;

public class ReceivedZipTest {
    private ReceivedZip.Item item(String name,byte[] bytes){
        return new ReceivedZip.Item(name,bytes.length,()->new ByteArrayInputStream(bytes));
    }
    @Test public void bytesAndDuplicateNames() throws Exception {
        ByteArrayOutputStream output=new ByteArrayOutputStream();
        byte[] big=new byte[200001];Arrays.fill(big,(byte)201);
        List<ReceivedZip.Item> items=Arrays.asList(item("same.jpg",new byte[]{1,2,3}),item("SAME.jpg",big),item("../वीडियो.mp4",new byte[0]),item("CON",new byte[]{9}));
        List<Integer> progress=new ArrayList<>();ReceivedZip.write(output,items,(n,total)->{assertEquals(4,total);progress.add(n);});
        try(ZipInputStream zip=new ZipInputStream(new ByteArrayInputStream(output.toByteArray()))){
            assertEquals("same.jpg",zip.getNextEntry().getName());assertArrayEquals(new byte[]{1,2,3},zip.readAllBytes());
            assertEquals("SAME (2).jpg",zip.getNextEntry().getName());assertArrayEquals(big,zip.readAllBytes());
            assertEquals("_वीडियो.mp4",zip.getNextEntry().getName());assertArrayEquals(new byte[0],zip.readAllBytes());
            assertEquals("_CON",zip.getNextEntry().getName());assertArrayEquals(new byte[]{9},zip.readAllBytes());
            assertNull(zip.getNextEntry());
        }
        assertEquals(Arrays.asList(1,2,3,4),progress);
    }
    @Test public void changedOrMissingSourceFails() throws Exception {
        try{ReceivedZip.write(new ByteArrayOutputStream(),Collections.singletonList(new ReceivedZip.Item("a",3,()->new ByteArrayInputStream(new byte[]{1}))),(n,t)->{});fail();}
        catch(IOException expected){assertTrue(expected.getMessage().contains("changed"));}
        try{ReceivedZip.write(new ByteArrayOutputStream(),Collections.singletonList(new ReceivedZip.Item("b",1,()->null)),(n,t)->{});fail();}
        catch(IOException expected){assertTrue(expected.getMessage().contains("unavailable"));}
    }
}
