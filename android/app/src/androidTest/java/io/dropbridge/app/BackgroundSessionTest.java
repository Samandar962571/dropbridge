package io.dropbridge.app;

import android.Manifest;
import android.app.NotificationManager;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.service.notification.StatusBarNotification;

import androidx.core.content.FileProvider;
import androidx.lifecycle.Lifecycle;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

/** Starts a real native room, sends a file while the activity is stopped, and
 * checks service-owned room continuity and the completed receipt after recreation.
 * Requires emulator/device private Wi-Fi and notification permission. */
@RunWith(AndroidJUnit4.class)
public class BackgroundSessionTest {
    private static void await(String label, BooleanSupplier ready)throws Exception{
        long expiry=System.nanoTime()+40_000_000_000L;
        while(!ready.getAsBoolean()){
            if(System.nanoTime()>expiry)fail("Timed out: "+label);
            Thread.sleep(100);
        }
    }
    private static <T> T main(java.util.function.Supplier<T> supplier){
        AtomicReference<T> result=new AtomicReference<>();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(()->result.set(supplier.get()));
        return result.get();
    }
    private static RoomClient.Transfer receivedOffer(RoomSession s,String name){
        return main(()->{
            for(RoomClient.Transfer t:s.transfers())if(t.file&&t.incoming&&name.equals(t.name))return t;
            return null;
        });
    }
    @Test public void roomAndTransferSurviveHomeAndActivityRecreation()throws Exception{
        Context app=ApplicationProvider.getApplicationContext();
        if(Build.VERSION.SDK_INT>=33)
            InstrumentationRegistry.getInstrumentation().getUiAutomation().grantRuntimePermission(app.getPackageName(),Manifest.permission.POST_NOTIFICATIONS);
        File dir=new File(app.getFilesDir(),"received");
        assertTrue(dir.exists()||dir.mkdirs());
        File source=File.createTempFile("background-session-",".bin",dir);
        byte[] expected=new byte[2*1024*1024];new Random(401).nextBytes(expected);
        try(OutputStream out=new FileOutputStream(source)){out.write(expected);}
        AtomicReference<RoomSession> holder=new AtomicReference<>();
        RoomClient guest=null;
        LocalRoomServer server=null;
        Uri completedUri=null;
        try(ActivityScenario<MainActivity> scenario=ActivityScenario.launch(MainActivity.class)){
            scenario.onActivity(a->holder.set(RoomSession.get(a)));
            RoomSession session=holder.get();
            // Managed emulators may finish booting before Wi-Fi gets its address.
            // Wait for the real private interface; fail rather than skip if absent.
            await("private Wi-Fi/LAN address",()->!main(()->session.nearby.availableAddresses()).isEmpty());
            List<String> addresses=main(()->session.nearby.availableAddresses());
            assertFalse("Emulator requires active private Wi-Fi/LAN",addresses.isEmpty());
            server=new LocalRoomServer(addresses.get(0),true);
            final String url=server.baseUrl();
            scenario.onActivity(a->{session.prepareRoom();session.client.create(url,"Background Test Host");});
            await("foreground service",()->main(session::serviceActive));
            await("host invitation",()->!main(session::currentInvite).isEmpty());
            AtomicReference<List<RoomClient.Peer>> guestPeers=new AtomicReference<>(Collections.emptyList());
            guest=new RoomClient(app,new RoomClient.Listener(){
                @Override public void onPeers(List<RoomClient.Peer> list){guestPeers.set(list);}
            });
            guest.join(main(session::currentInvite),"Background Test Guest",false);
            await("join request",()->!main(session::currentRequests).isEmpty());
            String guestId=main(()->session.currentRequests().get(0).id);
            session.client.approve(guestId,false);
            await("ready guest",()->guestPeers.get().stream().anyMatch(p->p.ready));
            String hostId=guestPeers.get().stream().filter(p->p.ready).findFirst().get().id;

            // Same lifecycle state Android uses after the user presses Home.
            scenario.moveToState(Lifecycle.State.CREATED);
            assertTrue(main(session::serviceActive));
            Uri sendUri=FileProvider.getUriForFile(app,app.getPackageName()+".files",source);
            guest.sendFile(Collections.singletonList(hostId),sendUri);
            await("file arriving while Activity stopped",()->{
                RoomClient.Transfer t=receivedOffer(session,source.getName());
                return t!=null&&t.canAccept;
            });
            session.client.acceptFile(receivedOffer(session,source.getName()).key,false);
            await("file completed while Activity stopped",()->{
                RoomClient.Transfer t=receivedOffer(session,source.getName());
                return t!=null&&t.complete&&t.uri!=null;
            });
            RoomClient.Transfer received=receivedOffer(session,source.getName());
            completedUri=received.uri;
            try(InputStream in=app.getContentResolver().openInputStream(completedUri);ByteArrayOutputStream bytes=new ByteArrayOutputStream()){
                assertNotNull(in);byte[] buffer=new byte[8192];int n;
                while((n=in.read(buffer))!=-1)bytes.write(buffer,0,n);
                assertArrayEquals(expected,bytes.toByteArray());
            }
            NotificationManager manager=app.getSystemService(NotificationManager.class);
            assertNotNull(manager);
            if(manager.areNotificationsEnabled()){
                await("completed notification",()->{
                    for(StatusBarNotification notification:manager.getActiveNotifications())
                        if(received.key.equals(notification.getTag())&&!notification.isOngoing()&&notification.getNotification().contentIntent!=null)return true;
                    return false;
                });
            }
            scenario.moveToState(Lifecycle.State.RESUMED);
            scenario.recreate();
            scenario.onActivity(a->{
                assertSame("Activity recreated but engine must survive",session,RoomSession.get(a));
                assertTrue(session.serviceActive());
                assertEquals(guestId,session.currentPeers().stream().filter(p->p.ready).findFirst().get().id);
            });
            scenario.onActivity(a->session.endRoom());
            await("explicit leave stops foreground service",()->!main(session::serviceActive));
        }finally{
            if(guest!=null)guest.shutdown();
            if(server!=null)server.close();
            if(holder.get()!=null)main(()->{holder.get().endRoom();return true;});
            if(completedUri!=null)app.getContentResolver().delete(completedUri,null,null);
            source.delete();
        }
    }
}
