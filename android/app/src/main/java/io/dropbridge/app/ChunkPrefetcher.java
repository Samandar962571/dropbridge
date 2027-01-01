package io.dropbridge.app;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/**
 * Bounded batch lookahead for direct uploads. The caller still sends in order
 * and owns the ACK window. A bounded batch of eight is prepared ahead of the current
 * batch to overlap file I/O and encryption with channel sends.
 * The caller owns the stream and must close it after this object.
 */
final class ChunkPrefetcher implements AutoCloseable {
    interface Encoder { byte[] encode(int sequence, byte[] data) throws Exception; }
    private final ExecutorService executor;
    private final InputStream stream;
    private final Encoder encoder;
    private final BooleanSupplier cancelled;
    private final long size;
    private final int chunkSize, total;
    private static final int BATCH = 8;
    private int next, batchFirst, batchIndex;
    private byte[][] batch;
    private Future<byte[][]> pending;
    private boolean closed;

    ChunkPrefetcher(ExecutorService executor, InputStream stream, long size,
                    int chunkSize, int start, Encoder encoder, BooleanSupplier cancelled) {
        if (size < 0 || chunkSize < 1 || size / chunkSize > Integer.MAX_VALUE - 1L)
            throw new IllegalArgumentException("Invalid transfer size");
        this.total = (int)(size / chunkSize + (size % chunkSize == 0 ? 0 : 1));
        if (start < 0 || start > total) throw new IllegalArgumentException("Invalid start");
        this.executor=executor; this.stream=stream; this.size=size; this.chunkSize=chunkSize;
        this.next=start; this.encoder=encoder; this.cancelled=cancelled;
    }

    private Future<byte[][]> prepare(int first) {
        return executor.submit(() -> {
            int count=Math.min(BATCH,total-first);
            byte[][] frames=new byte[count][];
            for(int i=0;i<count;i++) {
                int seq=first+i;
                if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
                    throw new IOException("Cancelled");
                int length=(int)Math.min(chunkSize, size-(long)seq*chunkSize);
                byte[] data=new byte[length];
                int pos=0;
                while (pos<length) {
                    if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
                        throw new IOException("Cancelled");
                    int n=stream.read(data,pos,length-pos);
                    if (n<0) throw new IOException("Source file changed");
                    if (n==0) {
                        int b=stream.read();
                        if (b<0) throw new IOException("Source file changed");
                        data[pos++]=(byte)b;
                    } else pos+=n;
                }
                frames[i]=encoder.encode(seq,data);
            }
            return frames;
        });
    }

    byte[] next(int expected) throws Exception {
        if (closed || expected!=next || next>=total) throw new IOException("Invalid chunk order");
        if (cancelled.getAsBoolean()) throw new IOException("Cancelled");
        if (batch==null || batchIndex==batch.length) {
            if (pending==null) pending=prepare(next);
            byte[][] prepared;
            while (true) {
                if (cancelled.getAsBoolean()) throw new IOException("Cancelled");
                try { prepared=pending.get(100,TimeUnit.MILLISECONDS); break; }
                catch (TimeoutException ignored) {}
                catch (ExecutionException e) {
                    if (e.getCause() instanceof Exception) throw (Exception)e.getCause();
                    throw new IOException("Chunk preparation failed",e.getCause());
                }
            }
            batch=prepared; batchFirst=next; batchIndex=0;
            int following=batchFirst+batch.length;
            pending=following<total?prepare(following):null;
        }
        byte[] frame=batch[batchIndex];
        batch[batchIndex++]=null; next++;
        return frame;
    }

    void checkEnd() throws IOException {
        if (closed || next!=total || pending!=null) throw new IOException("Incomplete transfer");
        if (stream.read()!=-1) throw new IOException("Source file changed");
    }

    @Override public void close() {
        closed=true;
        if (pending!=null) pending.cancel(true);
        pending=null; batch=null;
    }
}
