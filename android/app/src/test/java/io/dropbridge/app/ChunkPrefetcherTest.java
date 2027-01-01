package io.dropbridge.app;

import org.junit.Test;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.Assert.*;

public class ChunkPrefetcherTest {
    @Test public void encryptedBatchesPreserveOrderAndPartialTail() throws Exception {
        ExecutorService pool=Executors.newFixedThreadPool(2);
        try {
            int chunk=RoomCrypto.CHUNK;
            byte[] data=new byte[chunk*12+13],key=new byte[32];
            new Random(10).nextBytes(data);new Random(11).nextBytes(key);
            String id=RoomCrypto.id();
            CountDownLatch nextBatch=new CountDownLatch(1);
            try(ChunkPrefetcher p=new ChunkPrefetcher(pool,new ByteArrayInputStream(data),data.length,chunk,0,
                    (n,b)->{if(n==8)nextBatch.countDown();return RoomCrypto.packChunk(key,"room","a","b",id,n,b);},()->false)) {
                ByteArrayOutputStream received=new ByteArrayOutputStream();
                for(int n=0;n<13;n++) {
                    RoomCrypto.Chunk frame=RoomCrypto.unpackChunk(key,"room","a","b",p.next(n));
                    assertEquals(n,frame.seq);assertEquals(id,frame.id);received.write(frame.bytes);
                    if(n==0)assertTrue(nextBatch.await(3,TimeUnit.SECONDS));
                }
                p.checkEnd();assertArrayEquals(data,received.toByteArray());
            }
        } finally {pool.shutdownNow();}
    }
    @Test public void resumeAndRejectWrongOrderOrChangedSource() throws Exception {
        ExecutorService pool=Executors.newSingleThreadExecutor();
        try {
            try(ChunkPrefetcher p=new ChunkPrefetcher(pool,new ByteArrayInputStream(new byte[]{4,5,6}),7,4,1,(n,b)->b,()->false)) {
                try {p.next(0);fail("Wrong order");}catch(IOException expected){assertTrue(expected.getMessage().contains("order"));}
                assertArrayEquals(new byte[]{4,5,6},p.next(1));p.checkEnd();
            }
            try(ChunkPrefetcher p=new ChunkPrefetcher(pool,new ByteArrayInputStream(new byte[2]),4,4,0,(n,b)->b,()->false)) {
                try {p.next(0);fail("Truncated source");}catch(IOException expected){assertTrue(expected.getMessage().contains("Source file changed"));}
            }
            try(ChunkPrefetcher p=new ChunkPrefetcher(pool,new ByteArrayInputStream(new byte[5]),4,4,0,(n,b)->b,()->false)) {
                p.next(0);try {p.checkEnd();fail("Extended source");}catch(IOException expected){assertTrue(expected.getMessage().contains("Source file changed"));}
            }
        } finally {pool.shutdownNow();}
    }
    @Test public void cancellationAndEmptyFile() throws Exception {
        ExecutorService pool=Executors.newSingleThreadExecutor();
        AtomicBoolean cancelled=new AtomicBoolean(true);
        try {
            try(ChunkPrefetcher p=new ChunkPrefetcher(pool,new ByteArrayInputStream(new byte[4]),4,4,0,(n,b)->b,cancelled::get)) {
                try {p.next(0);fail("Cancelled");}catch(IOException expected){assertEquals("Cancelled",expected.getMessage());}
            }
            try(ChunkPrefetcher p=new ChunkPrefetcher(pool,new ByteArrayInputStream(new byte[0]),0,4,0,(n,b)->b,()->false)){p.checkEnd();}
        } finally {pool.shutdownNow();}
    }
}
