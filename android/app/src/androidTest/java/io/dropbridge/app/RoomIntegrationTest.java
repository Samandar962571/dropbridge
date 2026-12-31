package io.dropbridge.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.util.Log;

import androidx.core.content.FileProvider;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.*;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

/**
 * Android runtime integration: the actual RoomClient, KeyStore, OkHttp,
 * native WebRTC (if reachable), LocalRoomServer and FileProvider. Both peers
 * share one emulator installation, so device-ID uniqueness across physical
 * devices and radio hotspot creation still require real-device testing.
 */
@RunWith(AndroidJUnit4.class)
public class RoomIntegrationTest {
    private static final String TAG="DropBridgeIntegration";

    private static class TextEvent {
        final String text;
        final boolean clipboard,chat;
        TextEvent(String text,boolean clipboard,boolean chat){this.text=text;this.clipboard=clipboard;this.chat=chat;}
    }
    private static final class Probe implements RoomClient.Listener {
        volatile String state="",invite="";
        volatile boolean host;
        volatile List<RoomClient.Peer> peers=Collections.emptyList();
        volatile List<RoomClient.JoinRequest> requests=Collections.emptyList();
        final List<String> errors=new CopyOnWriteArrayList<>();
        final List<TextEvent> texts=new CopyOnWriteArrayList<>();
        final Map<String,RoomClient.Transfer> transfers=new ConcurrentHashMap<>();
        @Override public void onState(String state){this.state=state;}
        @Override public void onError(String reason){errors.add(reason);}
        @Override public void onRoom(String invite,boolean host){this.invite=invite;this.host=host;}
        @Override public void onPeers(List<RoomClient.Peer> peers){this.peers=peers;}
        @Override public void onRequests(List<RoomClient.JoinRequest> requests){this.requests=requests;}
        @Override public void onTransfer(RoomClient.Transfer transfer){transfers.put(transfer.key,transfer);}
        @Override public void onText(String name,String text,boolean clipboard,boolean chat){texts.add(new TextEvent(text,clipboard,chat));}
        RoomClient.Peer readyPeer(){for(RoomClient.Peer p:peers)if(p.ready)return p;return null;}
        boolean gotText(String text,boolean clipboard,boolean chat){
            for(TextEvent e:texts)if(text.equals(e.text)&&clipboard==e.clipboard&&chat==e.chat)return true;return false;
        }
        boolean delivered(String text){
            for(RoomClient.Transfer t:transfers.values())if(!t.incoming&&!t.file&&text.equals(t.text)&&t.complete&&t.status.startsWith("Delivered"))return true;
            return false;
        }
        RoomClient.Transfer file(boolean incoming,String name){
            for(RoomClient.Transfer t:transfers.values())if(t.file&&t.incoming==incoming&&name.equals(t.name))return t;
            return null;
        }
        String details(){return "state="+state+", confirmed peers="+peers.size()+", pending="+requests.size()+", errors="+errors;}
    }
    private static void waitFor(String what,long millis,BooleanSupplier condition,Probe... probes)throws Exception{
        long until=System.nanoTime()+millis*1_000_000L;
        while(!condition.getAsBoolean()){
            for(Probe probe:probes)if(!probe.errors.isEmpty())throw new AssertionError(what+": "+probe.details());
            if(System.nanoTime()>=until){
                StringBuilder details=new StringBuilder("Timed out: ").append(what);
                for(Probe p:probes)details.append("\n").append(p.details());
                throw new AssertionError(details.toString());
            }
            Thread.sleep(40);
        }
    }
    private static List<String> privateIps(Context context){
        Set<String> result=new LinkedHashSet<>();
        ConnectivityManager cm=(ConnectivityManager)context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if(cm!=null)for(Network network:cm.getAllNetworks()){
            NetworkCapabilities cap=cm.getNetworkCapabilities(network);
            if(cap==null||cap.hasTransport(NetworkCapabilities.TRANSPORT_VPN))continue;
            LinkProperties lp=cm.getLinkProperties(network);if(lp==null)continue;
            for(LinkAddress la:lp.getLinkAddresses()){
                InetAddress a=la.getAddress();
                if(a instanceof Inet4Address&&LocalRoomServer.isPrivateIpv4(a.getHostAddress()))result.add(a.getHostAddress());
            }
        }
        try{
            Enumeration<NetworkInterface> all=NetworkInterface.getNetworkInterfaces();
            while(all!=null&&all.hasMoreElements()){
                NetworkInterface iface=all.nextElement();if(!iface.isUp()||iface.isLoopback())continue;
                Enumeration<InetAddress> addrs=iface.getInetAddresses();
                while(addrs.hasMoreElements()){
                    InetAddress a=addrs.nextElement();
                    if(a instanceof Inet4Address&&LocalRoomServer.isPrivateIpv4(a.getHostAddress()))result.add(a.getHostAddress());
                }
            }
        }catch(Exception ignored){}
        return new ArrayList<>(result);
    }
    private static LocalRoomServer localServer(Context context,boolean suppressDirect)throws Exception{
        long deadline=System.nanoTime()+20_000_000_000L;
        Exception last=null;
        while(System.nanoTime()<deadline){
            for(String ip:privateIps(context)){
                try{
                    // Exercise the real private-interface validation and port,
                    // not the narrower test-only loopback fixture.
                    return suppressDirect?new LocalRoomServer(ip,true):new LocalRoomServer(ip);
                }catch(Exception e){last=e;}
            }
            Thread.sleep(250);
        }
        throw new AssertionError("Emulator has no usable private IPv4 interface or port 8766 unavailable. No LAN test was skipped.",last);
    }
    private static byte[] read(Context c,Uri uri)throws Exception{
        try(InputStream in=c.getContentResolver().openInputStream(uri);ByteArrayOutputStream out=new ByteArrayOutputStream()){
            assertNotNull(in);byte[] buffer=new byte[64*1024];int n;
            while((n=in.read(buffer))!=-1){if(out.size()+n>2*1024*1024)throw new AssertionError("Unexpected oversized file");out.write(buffer,0,n);}
            return out.toByteArray();
        }
    }

    @Test public void nativeEngineQrPairTextClipboardAndFile()throws Exception{exercise(false);}
    @Test public void nativeEngineMustDeliverWhenIceIsUnavailable()throws Exception{exercise(true);}

    @Test public void firstChatAndExternalOffersRequireApprovalAndSessionGrantIsScoped()throws Exception{
        Context app=ApplicationProvider.getApplicationContext();
        app.getSharedPreferences("dropbridge-native",Context.MODE_PRIVATE).edit().remove("trusted_devices").commit();
        Probe hp=new Probe(),gp=new Probe();File normal=null,chat=null;Uri saved=null;List<File> additional=new ArrayList<>();List<Uri> receivedMore=new ArrayList<>();
        try(LocalRoomServer server=localServer(app,true);RoomClient host=new RoomClient(app,hp)){
            waitFor("Host identity",10000,()->!host.deviceId().isEmpty(),hp);
            host.create(server.baseUrl(),"Policy Host");
            waitFor("Local room",20000,()->!hp.invite.isEmpty(),hp);
            try(RoomClient guest=new RoomClient(app,gp)){
                waitFor("Guest identity",10000,()->!guest.deviceId().isEmpty(),gp);
                guest.join(hp.invite,"Policy Guest",true);
                waitFor("Fresh signed guest proof",15000,()->!hp.requests.isEmpty()&&hp.requests.get(0).verified,hp,gp);
                host.approve(hp.requests.get(0).id,true);
                waitFor("Both peers remember and verify",20000,()->hp.readyPeer()!=null&&hp.readyPeer().trusted&&gp.readyPeer()!=null&&gp.readyPeer().trusted,hp,gp);
                File dir=new File(app.getFilesDir(),"received");assertTrue(dir.isDirectory()||dir.mkdirs());
                normal=File.createTempFile("policy-normal-",".bin",dir);chat=File.createTempFile("policy-chat-",".bin",dir);
                byte[] expected={10,20,30,40};try(OutputStream out=new FileOutputStream(normal)){out.write(expected);}try(OutputStream out=new FileOutputStream(chat)){out.write(expected);}
                List<String> target=Collections.singletonList(hp.readyPeer().id);
                guest.setAutoAcceptFiles(false);Thread.sleep(250);
                final String normalName=normal.getName(),chatName=chat.getName();
                host.sendFile(target,FileProvider.getUriForFile(app,app.getPackageName()+".files",normal));
                waitFor("Paused automatic file offer",30000,()->gp.file(true,normalName)!=null,hp,gp);
                Thread.sleep(700);assertTrue("Turning autoaccept off must pause even a trusted sender",gp.file(true,normalName).canAccept);
                guest.declineFile(gp.file(true,normalName).key);
                guest.setAutoAcceptFiles(true);Thread.sleep(250);
                host.sendChatFile(target,FileProvider.getUriForFile(app,app.getPackageName()+".files",chat),false);
                waitFor("Chat attachment offer",30000,()->gp.file(true,chatName)!=null,hp,gp);
                Thread.sleep(700);
                RoomClient.Transfer offer=gp.file(true,chatName);assertTrue(offer.chatFile);assertEquals("direct",offer.chatScope);
                assertTrue("Chat attachment requires manual approval even with trusted autoaccept enabled",offer.canAccept);
                guest.acceptFile(offer.key,true);
                waitFor("Approved chat file delivered",35000,()->gp.file(true,chatName).complete&&hp.file(false,chatName).complete,hp,gp);
                saved=gp.file(true,chatName).uri;assertNotNull(saved);assertArrayEquals(expected,read(app,saved));

                File next=File.createTempFile("policy-chat-next-",".bin",dir);additional.add(next);
                File group=File.createTempFile("policy-chat-group-",".bin",dir);additional.add(group);
                File direct=File.createTempFile("policy-direct-share-",".bin",dir);additional.add(direct);
                for(File f:additional)try(OutputStream out=new FileOutputStream(f)){out.write(expected);}
                host.sendChatFile(target,FileProvider.getUriForFile(app,app.getPackageName()+".files",next),false);
                waitFor("Subsequent direct chat file auto accepted",35000,()->gp.file(true,next.getName())!=null&&gp.file(true,next.getName()).complete&&hp.file(false,next.getName())!=null&&hp.file(false,next.getName()).complete,hp,gp);
                Uri nextUri=gp.file(true,next.getName()).uri;assertNotNull(nextUri);receivedMore.add(nextUri);assertArrayEquals(expected,read(app,nextUri));

                host.sendChatFile(target,FileProvider.getUriForFile(app,app.getPackageName()+".files",group),true);
                waitFor("Group chat attachment offer",30000,()->gp.file(true,group.getName())!=null,hp,gp);
                Thread.sleep(700);assertTrue("Direct chat consent must not enable group auto acceptance",gp.file(true,group.getName()).canAccept);
                guest.declineFile(gp.file(true,group.getName()).key);

                waitFor("Authenticated direct Share capability",10000,()->hp.readyPeer()!=null&&hp.readyPeer().directShareCapable,hp,gp);
                host.sendDirectShareFile(target,FileProvider.getUriForFile(app,app.getPackageName()+".files",direct));
                waitFor("Explicit external Share offer",30000,()->gp.file(true,direct.getName())!=null,hp,gp);
                Thread.sleep(700);RoomClient.Transfer directOffer=gp.file(true,direct.getName());
                assertTrue(directOffer.directShare);assertTrue("OS Share offer still requires receiver approval even if remembered",directOffer.canAccept);
                guest.acceptFile(directOffer.key,false);
                waitFor("Explicitly approved Share received",35000,()->gp.file(true,direct.getName()).complete&&hp.file(false,direct.getName())!=null&&hp.file(false,direct.getName()).complete,hp,gp);
                Uri directUri=gp.file(true,direct.getName()).uri;assertNotNull(directUri);receivedMore.add(directUri);assertArrayEquals(expected,read(app,directUri));
            }
        }finally{
            if(saved!=null)try{app.getContentResolver().delete(saved,null,null);}catch(Exception ignored){}
            if(normal!=null)normal.delete();if(chat!=null)chat.delete();
            for(Uri uri:receivedMore)try{app.getContentResolver().delete(uri,null,null);}catch(Exception ignored){}
            for(File extra:additional)extra.delete();
            app.getSharedPreferences("dropbridge-native",Context.MODE_PRIVATE).edit().remove("trusted_devices").commit();
        }
    }
    @Test public void mediaAndOrdinaryFilesUseSameExplicitTransferPath()throws Exception{
        Context app=ApplicationProvider.getApplicationContext();
        Probe hp=new Probe(),gp=new Probe();
        List<File> files=new ArrayList<>();List<Uri> received=new ArrayList<>();
        android.graphics.Bitmap bitmap=android.graphics.Bitmap.createBitmap(13,7,android.graphics.Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(android.graphics.Color.BLUE);
        try(LocalRoomServer server=localServer(app,true);RoomClient host=new RoomClient(app,hp)){
            waitFor("Media host identity",10000,()->!host.deviceId().isEmpty(),hp);
            host.create(server.baseUrl(),"Media Host");
            waitFor("Media host created room",20000,()->!hp.invite.isEmpty(),hp);
            try(RoomClient guest=new RoomClient(app,gp)){
                waitFor("Media guest identity",10000,()->!guest.deviceId().isEmpty(),gp);
                guest.join(hp.invite,"Media Guest",false);
                waitFor("Media guest asks to join",15000,()->!hp.requests.isEmpty(),hp,gp);
                host.approve(hp.requests.get(0).id,false);
                waitFor("Encrypted media peers",20000,()->hp.readyPeer()!=null&&gp.readyPeer()!=null,hp,gp);
                waitFor("Direct Share capability",10000,()->hp.readyPeer().directShareCapable,hp,gp);
                File dir=new File(app.getFilesDir(),"received");assertTrue(dir.isDirectory()||dir.mkdirs());
                for(String extension:new String[]{".png",".jpg",".mp4",".bin"}){
                    File source=File.createTempFile("mixed-media-",extension,dir);files.add(source);
                    try(FileOutputStream out=new FileOutputStream(source)){
                        if(extension.equals(".bin"))out.write(new byte[]{-1,0,1,2});
                        else if(extension.equals(".mp4"))out.write(java.util.Base64.getDecoder().decode("AAAAHGZ0eXBpc29tAAACAGlzb21pc28ybXA0MQAAA0Btb292AAAAbG12aGQAAAAAAAAAAAAAAAAAAAPoAAAD6AABAAABAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAACAAACa3RyYWsAAABcdGtoZAAAAAMAAAAAAAAAAAAAAAEAAAAAAAAD6AAAAAAAAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAEAAAAAAEAAAABAAAAAAACRlZHRzAAAAHGVsc3QAAAAAAAAAAQAAA+gAAAAAAAEAAAAAAeNtZGlhAAAAIG1kaGQAAAAAAAAAAAAAAAAAAEAAAABAAFXEAAAAAAAtaGRscgAAAAAAAAAAdmlkZQAAAAAAAAAAAAAAAFZpZGVvSGFuZGxlcgAAAAGObWluZgAAABR2bWhkAAAAAQAAAAAAAAAAAAAAJGRpbmYAAAAcZHJlZgAAAAAAAAABAAAADHVybCAAAAABAAABTnN0YmwAAADqc3RzZAAAAAAAAAABAAAA2m1wNHYAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAAAEAAQAEgAAABIAAAAAAAAAAETTGF2YzYxLjE5LjEwMSBtcGVnNAAAAAAAAAAAAAAAAAAY//8AAABgZXNkcwAAAAADgICATwABAASAgIBBIBEAAAAAAw1AAAAAoAWAgIAvAAABsAEAAAG1iRMAAAEAAAABIADEjYgADQCEAhRjAAABskxhdmM2MS4xOS4xMDEGgICAAQIAAAAQcGFzcAAAAAEAAAABAAAAFGJ0cnQAAAAAAAMNQAAAAKAAAAAYc3R0cwAAAAAAAAABAAAAAQAAQAAAAAAcc3RzYwAAAAAAAAABAAAAAQAAAAEAAAABAAAAFHN0c3oAAAAAAAAAFAAAAAEAAAAUc3RjbwAAAAAAAAABAAADbAAAAGF1ZHRhAAAAWW1ldGEAAAAAAAAAIWhkbHIAAAAAAAAAAG1kaXJhcHBsAAAAAAAAAAAAAAAALGlsc3QAAAAkqXRvbwAAABxkYXRhAAAAAQAAAABMYXZmNjEuNy4xMDMAAAAIZnJlZQAAABxtZGF0AAABswAQBwAAAbYWBRgqG2B4Ba8="));
                        else assertTrue(bitmap.compress(extension.equals(".png")?android.graphics.Bitmap.CompressFormat.PNG:android.graphics.Bitmap.CompressFormat.JPEG,95,out));
                    }
                    Uri uri=FileProvider.getUriForFile(app,app.getPackageName()+".files",source);
                    byte[] data=read(app,uri);
                    host.sendDirectShareFile(Collections.singletonList(hp.readyPeer().id),uri);
                    String name=source.getName();
                    waitFor("Media offer "+extension,30000,()->gp.file(true,name)!=null,hp,gp);
                    RoomClient.Transfer offer=gp.file(true,name);assertTrue(offer.directShare);assertTrue(offer.canAccept);
                    guest.acceptFile(offer.key,false);
                    waitFor("Media delivered "+extension,35000,()->gp.file(true,name).complete&&hp.file(false,name)!=null&&hp.file(false,name).complete,hp,gp);
                    Uri destination=gp.file(true,name).uri;assertNotNull(destination);received.add(destination);
                    assertArrayEquals(data,read(app,destination));
                }
            }
        }finally{
            bitmap.recycle();for(Uri uri:received)try{app.getContentResolver().delete(uri,null,null);}catch(Exception ignored){}
            for(File source:files)source.delete();
        }
    }
    private static void exercise(boolean forceRelay)throws Exception{
        Context app=ApplicationProvider.getApplicationContext();
        Probe hostProbe=new Probe(),guestProbe=new Probe();
        File source=null;
        Uri received=null;
        try(LocalRoomServer server=localServer(app,forceRelay);RoomClient host=new RoomClient(app,hostProbe)){
            waitFor("Android Keystore host identity",10000,()->!host.deviceId().isEmpty(),hostProbe);
            host.create(server.baseUrl(),"Instrumentation Host");
            waitFor("Native host created room",20000,()->hostProbe.host&&hostProbe.invite.startsWith(server.baseUrl()+"/#join="),hostProbe);
            assertEquals("LAN relay",host.route());
            try(RoomClient guest=new RoomClient(app,guestProbe)){
                waitFor("Android Keystore guest identity",10000,()->!guest.deviceId().isEmpty(),guestProbe);
                guest.join(hostProbe.invite,"Instrumentation Guest",false);
                waitFor("Host receives pending guest",15000,()->!hostProbe.requests.isEmpty(),hostProbe,guestProbe);
                assertEquals(1,hostProbe.requests.size());
                assertEquals("Instrumentation Guest",hostProbe.requests.get(0).name);
                assertNull("Pending guest must not be a usable peer",guestProbe.readyPeer());
                host.approve(hostProbe.requests.get(0).id,false);
                waitFor("Authenticated P-256/AES-GCM peers",20000,()->hostProbe.readyPeer()!=null&&guestProbe.readyPeer()!=null,hostProbe,guestProbe);
                assertEquals("LAN relay",guest.route());
                String guestId=hostProbe.readyPeer().id,hostId=guestProbe.readyPeer().id;
                assertNotEquals(guestId,hostId);
                List<String> toGuest=Collections.singletonList(guestId),toHost=Collections.singletonList(hostId);
                String sample="DropBridge native instrumentation — hello";
                String clipboard="Harmless test clipboard text";
                host.sendText(toGuest,sample,false);
                guest.sendText(toHost,clipboard,true);
                waitFor("Text and opt-in clipboard messages in both directions",12000,()->guestProbe.gotText(sample,false,false)&&hostProbe.gotText(clipboard,true,false)&&hostProbe.delivered(sample)&&guestProbe.delivered(clipboard),hostProbe,guestProbe);
                host.sendChat(toGuest,"Private test chat",false);
                waitFor("Private chat",10000,()->guestProbe.gotText("Private test chat",false,true)&&hostProbe.delivered("Private test chat"),hostProbe,guestProbe);
                File root=new File(app.getFilesDir(),"received");
                assertTrue(root.isDirectory()||root.mkdirs());
                source=File.createTempFile("room-integration-",".bin",root);
                byte[] expected=new byte[1024*1024];new Random(42).nextBytes(expected);
                try(OutputStream out=new FileOutputStream(source)){out.write(expected);}
                String filename=source.getName();
                Uri uri=FileProvider.getUriForFile(app,app.getPackageName()+".files",source);
                host.sendFile(toGuest,uri);
                waitFor("Native file offer",30000,()->guestProbe.file(true,filename)!=null,hostProbe,guestProbe);
                RoomClient.Transfer incoming=guestProbe.file(true,filename);
                assertTrue("First encounter must require acceptance",incoming.canAccept);
                guest.acceptFile(incoming.key,false);
                waitFor("Byte-exact 1 MiB native file completed",35000,()->{
                    RoomClient.Transfer r=guestProbe.file(true,filename),s=hostProbe.file(false,filename);
                    return r!=null&&s!=null&&r.complete&&s.complete;
                },hostProbe,guestProbe);
                incoming=guestProbe.file(true,filename);
                RoomClient.Transfer outgoing=hostProbe.file(false,filename);
                assertTrue(incoming.status,incoming.status.startsWith("Received"));
                assertTrue(outgoing.status,outgoing.status.startsWith("Delivered"));
                assertEquals(expected.length,incoming.size);assertEquals(expected.length,incoming.bytes);
                assertEquals(expected.length,outgoing.bytes);
                received=incoming.uri;assertNotNull(received);
                assertArrayEquals(expected,read(app,received));
                boolean relay=incoming.status.contains("LAN relay");
                assertEquals("Sender and receiver agree on actual transfer route",relay,outgoing.status.contains("LAN relay"));
                if(forceRelay)assertTrue("With ICE dropped, LAN-relay path is mandatory",relay);
                else assertTrue("Route status must report LAN relay or actual direct transfer: "+incoming.status,
                        relay||incoming.status.contains("direct")||incoming.status.contains("Direct")||incoming.status.contains("TURN relay"));
                Log.i(TAG,(forceRelay?"Forced LAN relay":"Normal transport")+" verified: "+incoming.status);
                // Host exit must terminate the guests, not leave approval or
                // stale peer keys behind. The ended event is expected here.
                host.leave();
                waitFor("Host leave",10000,()->"Disconnected".equals(hostProbe.state)&&hostProbe.peers.isEmpty());
                waitFor("Guest room ended",10000,()->"Disconnected".equals(guestProbe.state)&&guestProbe.peers.isEmpty());
            }
        }finally{
            if(received!=null)try{app.getContentResolver().delete(received,null,null);}catch(Exception ignored){}
            if(source!=null)source.delete();
        }
    }
}
