package io.dropbridge.app;

import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.ScrollView;
import android.widget.EditText;
import java.util.Collections;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

/** Actual native Activity entry point: no web wrapper and no public network needed. */
@RunWith(AndroidJUnit4.class)
public class MainActivityUiTest {
    private static boolean containsText(View view,String expected) {
        if(view instanceof TextView&&expected.contentEquals(((TextView)view).getText()))return true;
        if(view instanceof ViewGroup){
            ViewGroup group=(ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++)if(containsText(group.getChildAt(i),expected))return true;
        }
        return false;
    }
    private static View byText(View view,String expected){
        if(view instanceof TextView&&expected.contentEquals(((TextView)view).getText()))return view;
        if(view instanceof ViewGroup){ViewGroup group=(ViewGroup)view;for(int i=0;i<group.getChildCount();i++){View found=byText(group.getChildAt(i),expected);if(found!=null)return found;}}
        return null;
    }
    private static View byDescription(View view,String expected){
        if(expected.contentEquals(view.getContentDescription()==null?"":view.getContentDescription()))return view;
        if(view instanceof ViewGroup){ViewGroup group=(ViewGroup)view;for(int i=0;i<group.getChildCount();i++){View found=byDescription(group.getChildAt(i),expected);if(found!=null)return found;}}
        return null;
    }
    private static boolean withinScrollView(View view){
        android.view.ViewParent parent=view.getParent();while(parent instanceof View){if(parent instanceof ScrollView)return true;parent=parent.getParent();}return false;
    }
    private static boolean hasWebView(View view){
        if(view instanceof android.webkit.WebView)return true;
        if(view instanceof ViewGroup){
            ViewGroup group=(ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++)if(hasWebView(group.getChildAt(i)))return true;
        }
        return false;
    }
    @Test public void nativeHomeLauncherShowsActualPairingAndStorageControls(){
        try(ActivityScenario<MainActivity> scenario=ActivityScenario.launch(MainActivity.class)){
            scenario.onActivity(activity->{
                assertEquals("Launcher action must remain matchable by ActivityScenario",
                        Intent.ACTION_MAIN,activity.getIntent().getAction());
                View root=activity.getWindow().getDecorView();
                assertTrue(containsText(root,"DropBridge"));
                assertNotNull(byDescription(root,"Settings"));
                TextView brand=(TextView)byText(root,"DropBridge");
                assertEquals("Brand must not wrap onto a second line",1,brand.getMaxLines());
                assertTrue(containsText(root,"Create room"));
                assertTrue(containsText(root,"Receive directly"));
                assertNotNull(byDescription(root,"Scan QR code"));
                assertFalse("Scanner shortcut is outside scrolling home",withinScrollView(byDescription(root,"Scan QR code")));
                assertTrue(byDescription(root,"Scan QR code").isEnabled());
                assertNotNull(byDescription(root,"Open feature guide"));
                assertNotNull(byDescription(root,"Apply LAN preference"));
                assertFalse("Extra controls initially collapsed",containsText(root,"Join with code + PIN"));
                assertFalse(containsText(root,"Create online room"));
                assertNotNull(byText(root,"Other join options ↓"));
                byText(root,"Other join options ↓").performClick();
                root=activity.getWindow().getDecorView();
                assertTrue(containsText(root,"Create online room"));
                assertTrue(containsText(root,"Join with code + PIN"));
                byText(root,"Hide other join options ↑").performClick();
                root=activity.getWindow().getDecorView();
                assertFalse(containsText(root,"Join with code + PIN"));
                assertFalse(containsText(root,"Create local hotspot room"));
                byText(root,"Nearby & offline options ↓").performClick();
                root=activity.getWindow().getDecorView();
                assertTrue(containsText(root,"Find nearby devices"));
                assertTrue(containsText(root,"Make this device visible"));
                byText(root,"Other offline options ↓").performClick();
                root=activity.getWindow().getDecorView();
                assertTrue(containsText(root,"Create local hotspot room"));
                byText(root,"Hide offline options ↑").performClick();
                root=activity.getWindow().getDecorView();
                byText(root,"Hide nearby & offline options ↑").performClick();
                root=activity.getWindow().getDecorView();
                assertFalse("Received files live under Transfers, not the home screen",containsText(root,"Open received files"));
                assertNotNull(byDescription(root,"Connection mode"));
                View remembered=byDescription(root,"Toggle remembered devices");assertNotNull(remembered);
                remembered.performClick();root=activity.getWindow().getDecorView();
                assertTrue(containsText(root,"Remembered devices ↑"));
                byDescription(root,"Toggle remembered devices").performClick();
                root=activity.getWindow().getDecorView();assertTrue(containsText(root,"Remembered devices ↓"));
                assertFalse("MainActivity must be native, not a WebView wrapper",hasWebView(root));
            });
        }
    }
    @Test public void deviceNameIsRegisteredOnceAndAutomaticAttachmentsDefaultOff(){
        Context app=ApplicationProvider.getApplicationContext();
        android.content.SharedPreferences prefs=app.getSharedPreferences("dropbridge-ui",Context.MODE_PRIVATE);
        prefs.edit().remove("name").remove("autoSendAttachments").commit();
        String first;
        try(ActivityScenario<MainActivity> scenario=ActivityScenario.launch(MainActivity.class)){
            first=prefs.getString("name","");
            assertFalse("First launch persists the system name",first.isEmpty());
            assertFalse(prefs.getBoolean("autoSendAttachments",false));
        }
        try(ActivityScenario<MainActivity> scenario=ActivityScenario.launch(MainActivity.class)){
            assertEquals("Reopening preserves the registered name",first,prefs.getString("name",""));
            assertFalse(prefs.getBoolean("autoSendAttachments",false));
        }
    }
    @Test public void hostCanCollapseAndRestoreInvitationQr(){
        Context app=ApplicationProvider.getApplicationContext();
        app.getSharedPreferences("dropbridge-ui",Context.MODE_PRIVATE).edit().putString("mode","Normal").commit();
        try(ActivityScenario<MainActivity> scenario=ActivityScenario.launch(MainActivity.class)){
            scenario.onActivity(activity->{
                activity.onState("Connected");
                activity.onRoom("https://dropbridge-6oq8.onrender.com/#join=abcdefghijklmnopqrstuv",true);
                View root=activity.getWindow().getDecorView();View qr=byDescription(root,"DropBridge private invitation QR");
                assertNotNull(qr);qr.performClick();
                assertNull(byDescription(root,"DropBridge private invitation QR"));
                byText(root,"Show invitation QR ↓").performClick();
                assertNotNull(byDescription(root,"DropBridge private invitation QR"));
            });
        }
    }
    @Test public void privateChatUsesFixedComposerAndSeparatesGroupMessages(){
        Context app=ApplicationProvider.getApplicationContext();
        app.getSharedPreferences("dropbridge-ui",Context.MODE_PRIVATE).edit().putString("mode","Chat").commit();
        try(ActivityScenario<MainActivity> scenario=ActivityScenario.launch(MainActivity.class)){
            scenario.onActivity(activity->{
                activity.onState("Connected");activity.onRoom("",false);
                RoomClient.P peer=new RoomClient.P("0123456789abcdef01234567");
                peer.name="Private test peer";peer.key=new byte[32];
                activity.onPeers(Collections.singletonList(new RoomClient.Peer(peer)));
                View root=activity.getWindow().getDecorView();View composer=byDescription(root,"Chat message");
                assertNotNull(composer);assertFalse("Composer must be outside scroll",withinScrollView(composer));
                assertNotNull(byDescription(root,"Attach chat file"));assertNotNull(byDescription(root,"Send chat message"));
                for(int i=0;i<15;i++){
                    RoomClient.T msg=new RoomClient.T(peer,"test"+i,"Chat",0,true,false,false,true,"Received");
                    msg.text="Private message "+i;msg.chatScope="direct";msg.complete=true;
                    activity.onTransfer(new RoomClient.Transfer(msg));
                }
                RoomClient.T group=new RoomClient.T(peer,"group","Chat",0,true,false,false,true,"Received");
                group.text="Group-only message";group.chatScope="all";group.complete=true;activity.onTransfer(new RoomClient.Transfer(group));
                assertTrue(containsText(root,"Private message 14"));
                assertFalse("Group messages are not displayed in one-to-one chat",containsText(root,"Group-only message"));
                assertFalse("One-to-one bubbles should not repeat sender names",containsText(root,"Private test peer"));
                assertSame("New messages must not recreate composer",composer,byDescription(root,"Chat message"));
            });
        }finally{app.getSharedPreferences("dropbridge-ui",Context.MODE_PRIVATE).edit().putString("mode","Normal").commit();}
    }
    @Test public void androidShareIntentQueuesTextBeforeConnection(){
        Context context=ApplicationProvider.getApplicationContext();
        Intent intent=new Intent(context,MainActivity.class);
        intent.setAction(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TEXT,"Native share intent test text");
        try(ActivityScenario<MainActivity> scenario=ActivityScenario.launch(intent)){
            scenario.onActivity(activity->{
                assertEquals("Share action must remain matchable",Intent.ACTION_SEND,activity.getIntent().getAction());
                View root=activity.getWindow().getDecorView();
                assertTrue(containsText(root,"Queued share"));
                assertTrue(containsText(root,"Scan receiver QR"));
                assertTrue(containsText(root,"Text ready. 0 file(s) ready to send after pairing."));
                assertFalse(hasWebView(root));
            });
        }
    }
    @Test public void galleryShareIntentQueuesSelectedPhotosBeforeConnection()throws Exception{
        Context context=ApplicationProvider.getApplicationContext();
        java.io.File dir=new java.io.File(context.getFilesDir(),"received");assertTrue(dir.exists()||dir.mkdirs());
        java.io.File png=java.io.File.createTempFile("gallery-share-",".png",dir);
        java.io.File jpg=java.io.File.createTempFile("gallery-share-",".jpg",dir);
        android.graphics.Bitmap bitmap=android.graphics.Bitmap.createBitmap(8,6,android.graphics.Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(android.graphics.Color.GREEN);
        try{
            try(java.io.FileOutputStream out=new java.io.FileOutputStream(png)){assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,out));}
            try(java.io.FileOutputStream out=new java.io.FileOutputStream(jpg)){assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG,95,out));}
            android.net.Uri a=androidx.core.content.FileProvider.getUriForFile(context,context.getPackageName()+".files",png);
            android.net.Uri b=androidx.core.content.FileProvider.getUriForFile(context,context.getPackageName()+".files",jpg);
            Intent intent=new Intent(context,MainActivity.class).setAction(Intent.ACTION_SEND_MULTIPLE).setType("image/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            java.util.ArrayList<android.net.Uri> uris=new java.util.ArrayList<>();uris.add(a);uris.add(b);
            intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM,uris);
            android.content.ClipData clip=android.content.ClipData.newRawUri("Selected photo",a);clip.addItem(new android.content.ClipData.Item(b));intent.setClipData(clip);
            try(ActivityScenario<MainActivity> scenario=ActivityScenario.launch(intent)){
                scenario.onActivity(activity->{
                    View root=activity.getWindow().getDecorView();
                    assertTrue(containsText(root,"Queued share"));
                    assertTrue(containsText(root,"2 file(s) ready to send after pairing."));
                    assertTrue(containsText(root,"Scan receiver QR"));
                });
            }
        }finally{bitmap.recycle();png.delete();jpg.delete();}
    }
    @Test public void connectedNormalScreenKeepsFileAndPhotoControls(){
        Context context=ApplicationProvider.getApplicationContext();
        context.getSharedPreferences("dropbridge-ui",Context.MODE_PRIVATE).edit().putString("mode","Normal").commit();
        try(ActivityScenario<MainActivity> scenario=ActivityScenario.launch(MainActivity.class)){
            scenario.onActivity(activity->{
                activity.onState("Connected");activity.onRoom("",false);
                View root=activity.getWindow().getDecorView();
                assertTrue(containsText(root,"Attach files"));assertTrue(containsText(root,"Photos / videos"));
            });
        }
    }
    @Test public void fiveDestinationsKeepRoomAndDraftWhenHomeSelected(){
        Context context=ApplicationProvider.getApplicationContext();
        android.content.SharedPreferences prefs=context.getSharedPreferences("dropbridge-ui",Context.MODE_PRIVATE);
        prefs.edit().putString("mode","Normal").commit();
        try(ActivityScenario<MainActivity> scenario=ActivityScenario.launch(MainActivity.class)){
            scenario.onActivity(activity->{
                View root=activity.getWindow().getDecorView();
                for(String name:new String[]{"Home","Send","Chat","Transfers","Devices"})assertNotNull(byDescription(root,name+" navigation"));
                assertFalse(byDescription(root,"Send navigation").isEnabled());assertFalse(byDescription(root,"Chat navigation").isEnabled());
                View scanner=byDescription(root,"Scan QR code");assertNotNull(scanner);
                if(activity.getResources().getConfiguration().screenWidthDp<720){
                    ViewGroup nav=(ViewGroup)scanner.getParent();assertEquals("Center scan between two equal side groups",1,nav.indexOfChild(scanner));assertEquals(3,nav.getChildCount());
                }
                activity.onState("Connected");activity.onRoom("",false);root=activity.getWindow().getDecorView();
                assertFalse("Scanner cannot join while room is active",byDescription(root,"Scan QR code").isEnabled());
                EditText composer=(EditText)byDescription(root,"Text to send");
                assertNotNull(composer);composer.setText("Retain this draft");
                byDescription(root,"Home navigation").performClick();
                root=activity.getWindow().getDecorView();assertTrue(containsText(root,"Private room"));
                assertNull(byDescription(root,"Text to send"));assertFalse(containsText(root,"Create online room"));
                assertEquals("Normal",prefs.getString("mode",""));
                byDescription(root,"Send navigation").performClick();
                root=activity.getWindow().getDecorView();assertEquals("Retain this draft",((EditText)byDescription(root,"Text to send")).getText().toString());
                assertTrue(containsText(root,"Photos / videos"));
                byDescription(root,"Chat navigation").performClick();
                root=activity.getWindow().getDecorView();assertNotNull(byDescription(root,"Chat message"));
                assertEquals("Normal",prefs.getString("mode",""));
            });
        }
    }
    @Test public void eachThemeSurvivesActivityRecreationAndLegacyDarkMigrates(){
        Context context=ApplicationProvider.getApplicationContext();
        android.content.SharedPreferences prefs=context.getSharedPreferences("dropbridge-ui",Context.MODE_PRIVATE);
        String oldTheme=prefs.getString("theme",null);boolean oldDark=prefs.getBoolean("dark",false);
        try{
            for(String id:TossTheme.IDS){
                prefs.edit().putString("theme",id).commit();
                try(ActivityScenario<MainActivity> scenario=ActivityScenario.launch(MainActivity.class)){
                    scenario.recreate();
                    scenario.onActivity(activity->{
                        ViewGroup content=activity.findViewById(android.R.id.content);
                        android.graphics.drawable.ColorDrawable background=(android.graphics.drawable.ColorDrawable)content.getChildAt(0).getBackground();
                        assertEquals(TossTheme.of(id,false).background,background.getColor());
                        assertNotNull(byDescription(activity.getWindow().getDecorView(),"Settings"));
                    });
                    assertEquals(id,prefs.getString("theme",""));
                }
            }
            prefs.edit().remove("theme").putBoolean("dark",true).commit();
            try(ActivityScenario<MainActivity> scenario=ActivityScenario.launch(MainActivity.class)){
                scenario.onActivity(activity->{
                    ViewGroup content=activity.findViewById(android.R.id.content);
                    assertEquals(TossTheme.of("dark",false).background,((android.graphics.drawable.ColorDrawable)content.getChildAt(0).getBackground()).getColor());
                });
            }
        }finally{
            android.content.SharedPreferences.Editor restore=prefs.edit().putBoolean("dark",oldDark);
            if(oldTheme==null)restore.remove("theme");else restore.putString("theme",oldTheme);
            restore.commit();
        }
    }
}
