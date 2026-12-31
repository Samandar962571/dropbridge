package io.dropbridge.app;

import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

/** Real Android ContentResolver/AssetFileDescriptor paths, including a cloud-style pipe. */
@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion=29)
public class MediaSourceTest {
    private static final Uri SOURCE=Uri.parse("content://dropbridge.test.media/selected");
    private static byte[] image(Bitmap.CompressFormat format){
        Bitmap bitmap=Bitmap.createBitmap(7,5,Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.CYAN);
        ByteArrayOutputStream output=new ByteArrayOutputStream();
        assertTrue(bitmap.compress(format,95,output));
        bitmap.recycle();
        return output.toByteArray();
    }
    private static class Source extends ContentProvider {
        final byte[] data;
        final String name,mime;
        final Long reported;
        final File file;
        final boolean pipe;
        Source(byte[] data,String name,String mime,Long reported,File file,boolean pipe){
            this.data=data;this.name=name;this.mime=mime;this.reported=reported;this.file=file;this.pipe=pipe;
        }
        @Override public boolean onCreate(){return true;}
        @Override public String getType(Uri uri){return mime;}
        @Override public Cursor query(Uri uri,String[] columns,String selection,String[] args,String sort){
            MatrixCursor c=new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE});
            c.addRow(new Object[]{name,reported});return c;
        }
        @Override public AssetFileDescriptor openAssetFile(Uri uri,String mode)throws FileNotFoundException{
            if(!pipe)return new AssetFileDescriptor(ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY),0,AssetFileDescriptor.UNKNOWN_LENGTH);
            try {
                ParcelFileDescriptor[] pair=ParcelFileDescriptor.createPipe();
                new Thread(()->{
                    try(FileOutputStream out=new ParcelFileDescriptor.AutoCloseOutputStream(pair[1])){out.write(data);}
                    catch(IOException ignored){}
                },"test-photo-pipe").start();
                return new AssetFileDescriptor(pair[0],0,AssetFileDescriptor.UNKNOWN_LENGTH);
            }catch(IOException e){throw new FileNotFoundException(e.toString());}
        }
        @Override public Uri insert(Uri uri,ContentValues values){throw new UnsupportedOperationException();}
        @Override public int delete(Uri uri,String where,String[] args){throw new UnsupportedOperationException();}
        @Override public int update(Uri uri,ContentValues values,String where,String[] args){throw new UnsupportedOperationException();}
    }
    private static ContentResolver resolver(Context context,Source source){
        ProviderInfo info=new ProviderInfo();info.authority=SOURCE.getAuthority();info.applicationInfo=context.getApplicationInfo();
        source.attachInfo(context,info);
        return ContentResolver.wrap(source);
    }
    private static byte[] read(InputStream stream)throws IOException{
        try(InputStream in=stream;ByteArrayOutputStream out=new ByteArrayOutputStream()){
            assertNotNull(in);byte[] buffer=new byte[4096];int n;
            while((n=in.read(buffer))!=-1)if(n>0)out.write(buffer,0,n);
            return out.toByteArray();
        }
    }
    @Test public void pngWithKnownDescriptorAndNoMetadataStreamsWithoutCopy()throws Exception{
        Context context=ApplicationProvider.getApplicationContext();
        byte[] bytes=image(Bitmap.CompressFormat.PNG);
        File file=File.createTempFile("test-media-",".png",context.getCacheDir());
        try{
            Files.write(file.toPath(),bytes);
            ContentResolver resolver=resolver(context,new Source(bytes,"real.png","image/png",null,file,false));
            RoomClient.FileInfo info=RoomClient.inspectSource(resolver,context.getCacheDir(),SOURCE,()->false);
            assertEquals("real.png",info.name);assertEquals(bytes.length,info.size);assertNull(info.staged);
            assertArrayEquals(bytes,read(resolver.openInputStream(info.uri)));
        }finally{file.delete();}
    }
    @Test public void jpegPipeWithZeroMetadataUsesActualBytesAndExtension()throws Exception{
        Context context=ApplicationProvider.getApplicationContext();
        byte[] bytes=image(Bitmap.CompressFormat.JPEG);
        ContentResolver resolver=resolver(context,new Source(bytes,null,"image/jpeg",0L,null,true));
        RoomClient.FileInfo info=RoomClient.inspectSource(resolver,context.getCacheDir(),SOURCE,()->false);
        assertNotNull(info.staged);
        try{
            assertTrue(info.name.endsWith(".jpg")||info.name.endsWith(".jpeg"));
            assertEquals(bytes.length,info.size);assertArrayEquals(bytes,Files.readAllBytes(info.staged.toPath()));
        }finally{info.staged.delete();}
    }
    @Test public void conflictingMetadataStagesActualMediaAndRegularFileStillStreams()throws Exception{
        Context context=ApplicationProvider.getApplicationContext();
        byte[] bytes=image(Bitmap.CompressFormat.PNG);
        File file=File.createTempFile("test-media-",".png",context.getCacheDir());
        try{
            Files.write(file.toPath(),bytes);
            ContentResolver imageResolver=resolver(context,new Source(bytes,"original.png","image/png",1L,file,false));
            RoomClient.FileInfo info=RoomClient.inspectSource(imageResolver,context.getCacheDir(),SOURCE,()->false);
            assertNotNull(info.staged);
            try{assertEquals(bytes.length,info.size);assertArrayEquals(bytes,Files.readAllBytes(info.staged.toPath()));}
            finally{info.staged.delete();}
            byte[] data={0,1,2,3};Files.write(file.toPath(),data);
            ContentResolver documentResolver=resolver(context,new Source(data,"document.bin","application/octet-stream",4L,file,false));
            RoomClient.FileInfo ordinary=RoomClient.inspectSource(documentResolver,context.getCacheDir(),SOURCE,()->false);
            assertNull(ordinary.staged);assertEquals(data.length,ordinary.size);assertArrayEquals(data,read(documentResolver.openInputStream(ordinary.uri)));
        }finally{file.delete();}
    }
    @Test public void cancelledPipeRemovesTemporaryCopy()throws Exception{
        Context context=ApplicationProvider.getApplicationContext();
        byte[] bytes=image(Bitmap.CompressFormat.JPEG);
        File cache=new File(context.getCacheDir(),"media-test-"+System.nanoTime());assertTrue(cache.mkdir());
        try{
            ContentResolver resolver=resolver(context,new Source(bytes,"gallery.jpg","image/jpeg",0L,null,true));
            java.util.concurrent.atomic.AtomicInteger calls=new java.util.concurrent.atomic.AtomicInteger();
            try{
                RoomClient.inspectSource(resolver,cache,SOURCE,()->calls.incrementAndGet()>1);
                fail("Cancelled source should not become an offer");
            }catch(IOException expected){assertEquals("Cancelled",expected.getMessage());}
            assertArrayEquals(new String[0],cache.list());
        }finally{cache.delete();}
    }
}
