package io.dropbridge.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.core.content.ContextCompat;

import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * In-memory owner of the room engine. Activity is only a detachable observer;
 * no credentials, messages, or transfer URI are written to disk by this class.
 * The user-started foreground service keeps the engine and local network alive
 * across Home, app switching and activity recreation, not process termination.
 * All lifecycle and observer events are serialized on Android's main thread.
 */
final class RoomSession implements RoomClient.Listener, OfflineNetwork.Listener {
    private static RoomSession instance;
    static RoomSession get(Context context) {
        if(instance==null)instance=new RoomSession(context.getApplicationContext());
        return instance;
    }
    private final Context app;
    final RoomClient client;
    final OfflineNetwork nearby;
    private final Handler main=new Handler(Looper.getMainLooper());
    private RoomForegroundService service;
    private WeakReference<MainActivity> observer=new WeakReference<>(null);
    private boolean requested, startingOffline, disposed;
    private String state="Disconnected", invite="", verification="", code="", pin="", trustedPin="";
    private String offlineOrigin="", offlineSsid="", offlinePassword="", offlineStatus="";
    private long codeExpiry;
    private boolean host, entered;
    private List<RoomClient.Peer> peers=Collections.emptyList();
    private List<RoomClient.JoinRequest> requests=Collections.emptyList();
    private List<RoomClient.Remembered> remembered=Collections.emptyList();
    private List<RoomClient.Transfer> saved=Collections.emptyList();
    private final LinkedHashMap<String,RoomClient.Transfer> history=new LinkedHashMap<>();
    private RoomSession(Context context) {
        app=context;
        client=new RoomClient(app,this);
        nearby=new OfflineNetwork(app,this);
    }
    boolean active() {return requested || entered || !"Disconnected".equals(state);}
    // Main-thread snapshots used by the UI lifecycle integration test.
    List<RoomClient.Transfer> transfers(){return new java.util.ArrayList<>(history.values());}
    List<RoomClient.Peer> currentPeers(){return peers;}
    List<RoomClient.JoinRequest> currentRequests(){return requests;}
    String currentInvite(){return invite;}
    boolean serviceActive(){return service!=null;}
    private MainActivity ui(){MainActivity a=observer.get();return a!=null&&!a.isDestroyed()?a:null;}
    void attach(MainActivity a) {
        observer=new WeakReference<>(a);
        nearby.attach(a);
        a.onState(state);
        a.restoreLocalNetwork(offlineOrigin,offlineSsid,offlinePassword,offlineStatus,startingOffline);
        if(entered)a.onRoom(invite,host);
        a.onPeers(peers);a.onRequests(requests);a.onRemembered(remembered);a.onSavedFiles(saved);
        long remaining=codeExpiry-SystemClock.elapsedRealtime();
        if(remaining>0)a.onShortCode(code,pin,(int)Math.max(1,(remaining+999)/1000));
        if(!trustedPin.isEmpty())a.onTrustedPin(trustedPin);
        if(!verification.isEmpty())a.onVerification(verification);
        for(RoomClient.Transfer transfer:history.values())a.onTransfer(transfer);
    }
    void detach(MainActivity a){
        if(observer.get()==a)observer.clear();
        nearby.detach(a);
        if(!active()&&service==null&&ui()==null)dispose();
    }
    private void dispose(){
        if(disposed)return;disposed=true;
        main.removeCallbacksAndMessages(null);nearby.stop();client.shutdown();history.clear();
        if(instance==this)instance=null;
    }
    /** Invoked by a visible Activity before issuing an explicit room/connect action. */
    void prepareRoom() {requested=true;startingOffline=false;ensureForeground();}
    void prepareOfflineHost(){requested=true;startingOffline=true;ensureForeground();}
    void ensureForeground(){
        if(!active()||disposed||service!=null)return;
        try{ContextCompat.startForegroundService(app,new Intent(app,RoomForegroundService.class));}
        catch(RuntimeException error){
            MainActivity a=ui();if(a!=null)a.backgroundUnavailable();
        }
    }
    void attachService(RoomForegroundService owner) {
        service=owner;
        owner.refreshRoom(state,history.values());
        if(!active())owner.stopSelf();
    }
    void detachService(RoomForegroundService owner){
        if(service!=owner)return;
        service=null;
        // Unexpected service termination ends the live room. A fresh explicit
        // connection can be made later, but no indefinite hidden session.
        if(active())endRoom();
        if(ui()==null&&!active())dispose();
    }
    void foregroundUnavailable(){
        MainActivity a=ui();if(a!=null)a.backgroundUnavailable();
    }
    void endRoom(){
        requested=false;startingOffline=false;
        offlineOrigin=offlineSsid=offlinePassword=offlineStatus="";
        nearby.stop();client.leave();
        main.postDelayed(this::endIfDisconnected,800);
    }
    private void endIfDisconnected(){
        if(!"Disconnected".equals(state)||startingOffline)return;
        requested=false;entered=false;nearby.stop();
        offlineOrigin=offlineSsid=offlinePassword=offlineStatus="";
        if(service!=null)service.stopSelf();
        else try{app.stopService(new Intent(app,RoomForegroundService.class));}catch(RuntimeException ignored){}
        if(service==null&&ui()==null)dispose();
    }
    void cancelTransfer(String key){
        RoomClient.Transfer t=history.get(key);
        if(t!=null&&t.file&&!t.complete)client.cancelTransfer(key);
    }
    void confirmVerification(boolean yes){verification="";client.confirmShort(yes);}
    @Override public void onState(String value){
        state=value;
        if("Disconnected".equals(value)){
            entered=false;invite=verification=code=pin=trustedPin="";codeExpiry=0;
            history.clear();peers=Collections.emptyList();requests=Collections.emptyList();host=false;
            // RoomClient emits Disconnected immediately before Connecting for
            // every new room. Delay teardown until that transition is known.
            main.postDelayed(this::endIfDisconnected,800);
        }
        MainActivity a=ui();if(a!=null)a.onState(value);
        if(service!=null)service.refreshRoom(state,history.values());
    }
    @Override public void onError(String reason){
        MainActivity a=ui();if(a!=null)a.onError(reason);
        if("Disconnected".equals(state)&&!startingOffline)main.postDelayed(this::endIfDisconnected,800);
    }
    @Override public void onRoom(String invitation,boolean isHost){
        entered=true;requested=true;startingOffline=false;invite=invitation;host=isHost;
        verification="";
        MainActivity a=ui();if(a!=null)a.onRoom(invitation,isHost);
        if(service!=null)service.refreshRoom(state,history.values());
    }
    @Override public void onPeers(List<RoomClient.Peer> value){peers=value;MainActivity a=ui();if(a!=null)a.onPeers(value);}
    @Override public void onRequests(List<RoomClient.JoinRequest> value){
        requests=value;MainActivity a=ui();if(a!=null)a.onRequests(value);
    }
    @Override public void onShortCode(String c,String p,int seconds){
        code=c;pin=p;codeExpiry=SystemClock.elapsedRealtime()+Math.max(1,seconds)*1000L;
        MainActivity a=ui();if(a!=null)a.onShortCode(c,p,seconds);
    }
    @Override public void onTrustedPin(String value){trustedPin=value;MainActivity a=ui();if(a!=null)a.onTrustedPin(value);}
    @Override public void onVerification(String value){verification=value;MainActivity a=ui();if(a!=null)a.onVerification(value);}
    @Override public void onTransfer(RoomClient.Transfer transfer){
        history.put(transfer.key,transfer);
        // Keep active files; trim only terminal history to bound memory.
        if(history.size()>200){
            java.util.Iterator<RoomClient.Transfer> iterator=history.values().iterator();
            while(history.size()>200&&iterator.hasNext())if(iterator.next().complete)iterator.remove();
        }
        if(service!=null){service.transferChanged(transfer);service.refreshRoom(state,history.values());}
        MainActivity a=ui();if(a!=null)a.onTransfer(transfer);
    }
    @Override public void onText(String name,String value,boolean clip,boolean chat){
        MainActivity a=ui();if(a!=null)a.onText(name,value,clip,chat);
    }
    @Override public void onClipboardText(String peer,String value){
        // Detached/background UI must never trigger clipboard writes.
        MainActivity a=ui();if(a!=null&&a.hasWindowFocus())a.onClipboardText(peer,value);
    }
    @Override public void onRemembered(List<RoomClient.Remembered> value){remembered=value;MainActivity a=ui();if(a!=null)a.onRemembered(value);}
    @Override public void onSavedFiles(List<RoomClient.Transfer> value){saved=value;MainActivity a=ui();if(a!=null)a.onSavedFiles(value);}
    @Override public void onOfflineStatus(String message){offlineStatus=message;MainActivity a=ui();if(a!=null)a.onOfflineStatus(message);}
    @Override public void onOfflineReady(String origin,String ssid,String password){
        offlineOrigin=origin;offlineSsid=ssid;offlinePassword=password;offlineStatus="Local network ready";
        MainActivity a=ui();
        if(a!=null)a.onOfflineReady(origin,ssid,password);
        else if(startingOffline){
            prepareRoom();
            String name=app.getSharedPreferences("dropbridge-ui",Context.MODE_PRIVATE).getString("name",android.os.Build.MODEL);
            client.create(origin,name);
        }
    }
    @Override public void onOfflineError(String message){
        startingOffline=false;
        offlineOrigin=offlineSsid=offlinePassword="";offlineStatus=message;
        MainActivity a=ui();if(a!=null&&a.tryAutoOnlineFallback(message))return;
        if(a!=null)a.onOfflineError(message);
        if(active())endRoom();
    }
}
