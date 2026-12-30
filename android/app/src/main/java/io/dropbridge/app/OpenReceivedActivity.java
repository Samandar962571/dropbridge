package io.dropbridge.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.widget.Toast;

/** Non-exported, user-tapped notification opens only a received app-private
 * content URI, with a temporary read-only grant to Android's chosen viewer. */
public final class OpenReceivedActivity extends Activity {
    @Override public void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        try{
            Uri uri=getIntent().getData();
            if(uri==null||!"content".equals(uri.getScheme())||!getPackageName().concat(".files").equals(uri.getAuthority()))
                throw new SecurityException("Not a received file");
            try(ParcelFileDescriptor file=getContentResolver().openFileDescriptor(uri,"r")){
                if(file==null)throw new IllegalStateException("File no longer available");
            }
            String mime=getContentResolver().getType(uri);
            Intent view=new Intent(Intent.ACTION_VIEW).setDataAndType(uri,mime==null?"application/octet-stream":mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            view.setClipData(ClipData.newRawUri("DropBridge received file",uri));
            startActivity(view);
        }catch(RuntimeException|java.io.IOException e){
            Toast.makeText(this,"No viewer available or the file was removed. Open Received files in DropBridge.",Toast.LENGTH_LONG).show();
            startActivity(new Intent(this,MainActivity.class).setAction(RoomForegroundService.INBOX)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP));
        }finally{finish();}
    }
}
