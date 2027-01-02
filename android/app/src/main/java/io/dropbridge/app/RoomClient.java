package io.dropbridge.app;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.RouteInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;
import androidx.core.content.FileProvider;
import java.io.*;
import java.net.InetAddress;
import java.net.URI;
import java.security.KeyPair;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import okhttp3.*;
import okio.ByteString;
import org.json.JSONArray;
import org.json.JSONObject;

/** Native v4 room protocol. All mutable room state lives on one executor.
 * File upload workers maintain bounded ACK windows, never buffer whole files. */
public final class RoomClient implements AutoCloseable {
    public static final String ONLINE="https://dropbridge-6oq8.onrender.com";
    static final long MIB=1024L*1024L, ONLINE_LIMIT=50*MIB, LAN_LIMIT=1024*MIB;
    static final int MAX_ACTIVE=12, ACK_EVERY=8, WINDOW=24, MAX_SAVED=200;
    static final long MAX_DISK=1024*MIB;
    static final String PARTIAL="._dropbridge-incomplete";
    public interface Listener {
        default void onState(String state){}
        default void onError(String reason){}
        default void onRoom(String invite,boolean host){}
        default void onPeers(List<Peer> peers){}
        default void onRequests(List<JoinRequest> requests){}
        default void onShortCode(String code,String pin,int seconds){}
        default void onTrustedPin(String pin){}
        default void onVerification(String sas){}
        default void onTransfer(Transfer transfer){}
        default void onText(String name,String text,boolean clipboard,boolean chat){}
        default void onClipboardText(String peerId,String text){}
        default void onRemembered(List<Remembered> list){}
        default void onSavedFiles(List<Transfer> list){}
    }
    public static final class Peer {
        public final String id,name,fingerprint,routeLabel;
        public final boolean host,ready,trusted,direct,directShareCapable;
        Peer(P p){id=p.id;name=p.name;fingerprint=p.fingerprint;host=p.host;ready=p.key!=null;trusted=p.autoAccept;directShareCapable=p.directShareCapable;direct=p.rtc!=null&&p.rtc.ready();routeLabel=direct?p.rtc.routeLabel():"";}
    }
    public static final class JoinRequest {
        public final String id,name,sas;
        public final boolean verified,remembered,identityOffered,automatic;
        JoinRequest(Pending p){id=p.id;name=p.name;sas=p.sas;verified=p.verified;remembered=p.remembered;identityOffered=pubValid(p.devicePub);automatic=p.sent||(p.trusted&&!p.verified);}
    }
    public static final class Transfer {
        public final String key,name,peerName,status,text,peerId,chatScope;
        public final boolean chatFile,directShare;
        public final boolean incoming,file,clipboard,chat,complete,canAccept;
        public final long size,bytes;
        public final Uri uri;
        Transfer(T t){key=t.key;name=t.name;peerName=t.peerName;status=t.status;text=t.text;peerId=t.peer;chatScope=t.chatScope;chatFile=t.chatFile;directShare=t.directShare;
            incoming=t.incoming;file=t.file;clipboard=t.clipboard;chat=t.chat;complete=t.complete;canAccept=t.canAccept;
            size=t.size;bytes=t.bytes;uri=t.uri;}
    }
    public static final class Remembered {
        public final String id,name,pub,base,handle;
        public final boolean host;
        Remembered(String id,String name,String pub,String base,String handle,boolean host){this.id=id;this.name=name;this.pub=pub;this.base=base;this.handle=handle;this.host=host;}
    }
    static final class P {
        final String id;String name="Device",remotePub="",fingerprint="",stablePub="";
        boolean host,announced,autoAccept,paused,chatFiles,directShareCapable;long maxReceive=128*MIB;byte[] key;
        final ChatSessionConsent chatConsent=new ChatSessionConsent();
        JSONObject fileChallenge;String pendingHandle;final ArrayDeque<JSONObject> earlySignals=new ArrayDeque<>();volatile RtcLink rtc;boolean supportsRtc;long rtcStarted;
        P(String id){this.id=id;}
    }
    static class Pending {
        final String id,name,devicePub;String sas="",pub="",nonce="",handle="";
        boolean verified,remembered,shortPair,sent,wantRemember,trusted,nearby;
        KeyPair local;byte[] key;JSONObject challenge;
        Pending(String id,String name,String pub){this.id=id;this.name=name;this.devicePub=pub;}
    }
    static class Guest {
        final KeyPair local;String room="",id="",host="",wrapped="";
        byte[] key;boolean confirmed,finished,nearby;Remembered trusted;String serverChallengeNonce="";
        Guest(KeyPair local){this.local=local;}
    }
    static class T {
        final String key,id,peer,peerName,name;
        final boolean incoming,file,clipboard,chat;
        final long size;String status,text="",chatScope="direct"; boolean chatFile,directShare;
        volatile boolean complete,canAccept,cancelled;volatile long bytes;Uri uri;
        T(P p,String id,String name,long size,boolean in,boolean file,boolean clip,boolean chat,String status){
            this.key=p.id+":"+id;this.id=id;peer=p.id;peerName=p.name;this.name=name;this.size=size;
            incoming=in;this.file=file;clipboard=clip;this.chat=chat;this.status=status;
        }
    }
    static final class In extends T {
        File temp,finalFile;OutputStream out;int seq;boolean accepted;long lastAck,lastProgress;String route="relay";
        In(P p,String id,String name,long size){super(p,id,name,size,true,true,false,false,"Accept this file?");canAccept=true;}
    }
    static final class Out extends T {
        volatile int sent=-1,ack=-2;volatile String route="relay",resumeNonce="";JSONObject resumeResponse;
        Out(P p,String id,String name,long size){super(p,id,name,size,false,true,false,false,"Waiting for acceptance");}
        synchronized void acknowledge(int seq){if(seq< -1||seq>sent)return;if(seq>ack)ack=seq;notifyAll();}
        synchronized void resume(JSONObject m){if(resumeNonce.equals(m.optString("nonce"))){resumeResponse=m;notifyAll();}}
        synchronized JSONObject awaitResume(String nonce)throws Exception{long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);while(!cancelled&&(resumeResponse==null||!nonce.equals(resumeResponse.optString("nonce")))){long left=until-System.nanoTime();if(left<=0)throw new IOException("Recovery timed out");TimeUnit.NANOSECONDS.timedWait(this,left);}if(cancelled)throw new IOException(status);return resumeResponse;}
        synchronized void abort(String reason){cancelled=true;status=reason;notifyAll();}
        synchronized void awaitAck(int seq,long timeout) throws Exception{
            long until=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeout);
            while(ack<seq&&!cancelled){long left=until-System.nanoTime();if(left<=0)throw new IOException(seq==-1?"Acceptance timed out":"Transfer stalled");TimeUnit.NANOSECONDS.timedWait(this,left);}
            if(cancelled)throw new IOException(status);
        }
    }
    private final Context context;private final Listener listener;private final Handler main=new Handler(Looper.getMainLooper());
    private final ScheduledExecutorService serial=Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService uploads=Executors.newFixedThreadPool(3);
    private final ExecutorService chunkPreparation=Executors.newFixedThreadPool(3);
    private final SharedPreferences prefs;
    private final Semaphore inboundSlots=new Semaphore(256);
    private final Map<String,P> peers=new LinkedHashMap<>();
    private final Map<String,Pending> pending=new LinkedHashMap<>();
    private final Map<String,In> incoming=new LinkedHashMap<>();
    private final Map<String,T> outgoing=new LinkedHashMap<>();
    private final LinkedHashMap<String,Integer> completed=new LinkedHashMap<>();
    private final LinkedHashSet<String> seen=new LinkedHashSet<>();
    private final Map<String,Remembered> trust=new LinkedHashMap<>();
    private final Set<String> deniedTrust=new HashSet<>();
    private volatile List<Remembered> rememberedSnapshot=Collections.emptyList();
    private volatile List<Transfer> savedSnapshot=Collections.emptyList();
    private volatile NativeIdentity device;
    private volatile boolean closed,host,connected,lan;
    private volatile String base=ONLINE,secret="",room="",me="",deviceName,state="Disconnected";
    private volatile long relayLimit=ONLINE_LIMIT;
    private boolean rememberJoin=true;
    private boolean autoAcceptFiles=true,autoAcceptJoins=true;
    private KeyPair ephemeral;
    private String epub="",localProof="";
    private volatile WebSocket socket;
    private OkHttpClient http;
    private int generation;
    private Guest guest;
    private String pendingId="",pendingHost="",resumeToken="",resumePeer="",trustPin="";
    private boolean reconnecting;
    private long reconnectDeadline;
    private int reconnectAttempts;
    private long reservedBytes;
    private ScheduledFuture<?> pingWatchdog;
    private String onlineError="";
    public RoomClient(Context context,Listener listener){
        this.context=context.getApplicationContext();this.listener=listener;
        prefs=this.context.getSharedPreferences("dropbridge-native",Context.MODE_PRIVATE);
        String fallback=Build.MODEL==null||Build.MODEL.trim().isEmpty()?"Android device":Build.MODEL;
        deviceName=cleanName(prefs.getString("device_name",fallback));
        serial.execute(()->{
            try{device=new NativeIdentity();loadTrust();post(()->listener.onRemembered(rememberedSnapshot));}catch(Exception e){error("Device identity unavailable");}
            cleanupPartials();refreshSavedFiles();
        });
    }
    private void run(Checked action){if(closed)return;serial.execute(()->{if(closed)return;try{action.run();}catch(Exception e){error(e.getMessage()==null?"Connection error":e.getMessage());}});}
    private interface Checked{void run()throws Exception;}
    private boolean enqueueInbound(Checked action){
        if(closed||!inboundSlots.tryAcquire())return false;
        try{serial.execute(()->{try{if(!closed)action.run();}catch(Exception e){error(e.getMessage()==null?"Invalid peer frame":e.getMessage());}finally{inboundSlots.release();}});return true;}
        catch(RejectedExecutionException e){inboundSlots.release();return false;}
    }
    private void post(Runnable r){if(!closed)main.post(()->{if(!closed)r.run();});}
    private void state(String value){state=value;post(()->listener.onState(value));}
    private void error(String reason){final String safe=reason==null?"Connection error":reason;post(()->listener.onError(safe));}
    private void emitPeers(){List<Peer> list=new ArrayList<>();for(P p:peers.values())list.add(new Peer(p));post(()->listener.onPeers(list));}
    private void emitRequests(){List<JoinRequest> list=new ArrayList<>();for(Pending p:pending.values())list.add(new JoinRequest(p));post(()->listener.onRequests(list));}
    private void emit(T t){Transfer snap=new Transfer(t);post(()->listener.onTransfer(snap));}
    static JSONObject obj(Object... entries){JSONObject d=new JSONObject();try{for(int i=0;i<entries.length;i+=2)d.put((String)entries[i],entries[i+1]);}catch(Exception e){throw new IllegalArgumentException(e);}return d;}
    static String cleanName(String n){n=n==null?"":n.replaceAll("[\\p{Cntrl}]","").trim();return n.isEmpty()?"Android device":n.substring(0,Math.min(32,n.length()));}
    static String safeFile(String n){n=n==null?"":n.replaceAll("[/\\\\\\p{Cntrl}]","_").trim();if(n.equals(".")||n.equals("..")||n.isEmpty())n="download";return n.substring(0,Math.min(180,n.length()));}
    static boolean idValid(String id){return id!=null&&id.matches("[A-Za-z0-9_-]{22}");}
    static boolean peerValid(String id){return id!=null&&id.matches("[a-f0-9]{24}");}
    static boolean pubValid(String pub){return pub!=null&&pub.matches("[A-Za-z0-9_-]{87}");}
    static boolean handleValid(String h){return h!=null&&h.matches("[a-f0-9]{64}");}
    static boolean matching(JSONObject a,JSONObject b){if(a==null||b==null||a.length()!=b.length())return false;Iterator<String> keys=a.keys();while(keys.hasNext()){String k=keys.next();if(!Objects.equals(a.optString(k),b.optString(k)))return false;}return true;}
    static String normalizeBase(String input) throws Exception{
        URI u=new URI(input.trim());if(u.getUserInfo()!=null||u.getQuery()!=null||u.getFragment()!=null||u.getHost()==null||(u.getPath()!=null&&!u.getPath().isEmpty()&&!u.getPath().equals("/")))throw new IOException("Invalid DropBridge address");
        if("https".equals(u.getScheme())&&u.getHost().equalsIgnoreCase("dropbridge-6oq8.onrender.com")&&(u.getPort()==-1||u.getPort()==443))return ONLINE;
        if(!"http".equals(u.getScheme())||u.getPort()!=8766||!u.getHost().matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}"))throw new IOException("Use the official site or a private LAN address");
        String[] q=u.getHost().split("\\.");int[] a=new int[4];for(int i=0;i<4;i++){a[i]=Integer.parseInt(q[i]);if(a[i]>255||!q[i].equals(String.valueOf(a[i])))throw new IOException("Invalid LAN address");}
        if(!(a[0]==10||a[0]==172&&a[1]>=16&&a[1]<=31||a[0]==192&&a[1]==168||a[0]==169&&a[1]==254)||a[3]==0||a[3]==255)throw new IOException("LAN address must be private IPv4");
        return "http://"+u.getHost()+":8766";
    }
    static String[] parseInvite(String invitation) throws Exception {
        String s=invitation.trim();if(idValid(s)){RoomCrypto.room(s);return new String[]{ONLINE,s};}
        URI u=new URI(s);String fragment=u.getRawFragment();
        if(fragment==null||!fragment.startsWith("join=")||u.getQuery()!=null||u.getUserInfo()!=null||
                !(u.getPath()==null||u.getPath().isEmpty()||u.getPath().equals("/")))throw new IOException("Scan a valid DropBridge QR code");
        String secret=fragment.substring(5);RoomCrypto.room(secret);
        return new String[]{normalizeBase(u.getScheme()+"://"+u.getRawAuthority()),secret};
    }
    private OkHttpClient makeHttp(String server){
        final URI origin;
        try{origin=URI.create(normalizeBase(server));}
        catch(Exception e){throw new IllegalArgumentException("Invalid room origin",e);}
        final int port=origin.getPort()==-1?443:origin.getPort();
        OkHttpClient.Builder b=new OkHttpClient.Builder()
                .addInterceptor(chain->{
                    okhttp3.HttpUrl url=chain.request().url();
                    if(!url.scheme().equals(origin.getScheme())||!url.host().equalsIgnoreCase(origin.getHost())||url.port()!=port)
                        throw new IOException("Room request left the approved origin");
                    return chain.proceed(chain.request());
                }).connectTimeout(13,TimeUnit.SECONDS).readTimeout(65,TimeUnit.SECONDS).pingInterval(20,TimeUnit.SECONDS)
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(true);
        // Android may keep mobile data as the default network when attached
        // to an offline hotspot. Route only this client's LAN sockets via
        // a reachable directly-connected Wi-Fi/Ethernet network.
        if(server.startsWith("http:")&&!host)try{
            InetAddress target=InetAddress.getByName(URI.create(server).getHost());
            ConnectivityManager cm=(ConnectivityManager)context.getSystemService(Context.CONNECTIVITY_SERVICE);
            for(Network n:cm.getAllNetworks()){
                LinkProperties lp=cm.getLinkProperties(n);
                if(lp==null)continue;
                boolean local=false;for(RouteInfo r:lp.getRoutes())if((r.getGateway()==null||r.getGateway().isAnyLocalAddress())&&r.getDestination().getPrefixLength()>0&&r.getDestination().contains(target)){local=true;break;}
                if(local){b.socketFactory(n.getSocketFactory());break;}
            }
        }catch(Exception ignored){}
        return b.build();
    }
    public boolean isHost(){return host;}
    public String invite(){return secret.isEmpty()?"":base+"/#join="+secret;}
    public String route(){return lan?"LAN relay":"Server relay";}
    public String route(Peer p){return p.direct?(p.routeLabel==null||p.routeLabel.isEmpty()?"Direct (route unverified)":p.routeLabel):route();}
    public String deviceName(){return deviceName;}
    public void setDeviceName(String n){deviceName=cleanName(n);prefs.edit().putString("device_name",deviceName).apply();}
    public void setAutoAcceptFiles(boolean value){run(()->{autoAcceptFiles=value;emitPeers();});}
    public void setAutoAcceptJoins(boolean value){run(()->autoAcceptJoins=value);}
    private boolean mayAutoAccept(P p,In in){
        return p.key!=null&&!in.directShare&&(in.chatFile?p.chatConsent.allows(in.chatScope):
            autoAcceptFiles&&p.autoAccept&&rememberedAny(p.fingerprint)!=null&&!p.paused);
    }
    public String deviceId(){return device==null?"":device.id;}
    public List<Remembered> remembered(){return rememberedSnapshot;}
    public List<Transfer> savedFiles(){return savedSnapshot;}
    private void loadTrust()throws Exception{
        JSONArray list=new JSONArray(prefs.getString("trusted_devices","[]"));trust.clear();
        for(int i=0;i<Math.min(100,list.length());i++)try{
            JSONObject d=list.getJSONObject(i);String pub=d.getString("pub"),id=RoomCrypto.fingerprint(pub);
            if(!id.equals(d.getString("id")))continue;
            String handle=d.optString("handle");if(!handleValid(handle))handle="";
            String savedBase=normalizeBase(d.optString("base",ONLINE));boolean role=d.optBoolean("host");
            trust.put(trustKey(id,role,savedBase),new Remembered(id,cleanName(d.optString("name")),pub,savedBase,handle,role));
        }catch(Exception ignored){}
        rememberedSnapshot=Collections.unmodifiableList(new ArrayList<>(trust.values()));
    }
    private void saveTrust(){
        JSONArray list=new JSONArray();for(Remembered r:trust.values())list.put(obj("id",r.id,"name",r.name,"pub",r.pub,"base",r.base,"handle",r.handle,"host",r.host));
        prefs.edit().putString("trusted_devices",list.toString()).apply();
        rememberedSnapshot=Collections.unmodifiableList(new ArrayList<>(trust.values()));
        post(()->listener.onRemembered(rememberedSnapshot));
    }
    private static String trustKey(String id,boolean host,String base){return id+"|"+host+"|"+base;}
    private Remembered lookup(String id,boolean role){return trust.get(trustKey(id,role,base));}
    private Remembered rememberedAny(String id){for(Remembered r:trust.values())if(r.id.equals(id))return r;return null;}
    private void remember(String pub,String name,boolean remoteHost,String handle)throws Exception{
        String id=RoomCrypto.fingerprint(pub),key=trustKey(id,remoteHost,base);if(trust.size()>=100&&!trust.containsKey(key))throw new IOException("Remembered device list full");
        Remembered old=trust.get(key);if(handle==null||handle.isEmpty())handle=old!=null&&old.host==remoteHost&&old.base.equals(base)?old.handle:"";
        trust.put(key,new Remembered(id,cleanName(name),pub,base,handle,remoteHost));deniedTrust.remove(id);saveTrust();
    }
    public void forgetDevice(String fingerprint){run(()->{trust.values().removeIf(r->r.id.equals(fingerprint));deniedTrust.add(fingerprint);for(P p:peers.values())if(fingerprint.equals(p.fingerprint)){p.autoAccept=false;p.pendingHandle=null;p.chatConsent.clear();}saveTrust();emitPeers();registerTrusted();});}
    public void revokeAutoAccept(String peerId){run(()->{P p=peers.get(peerId);if(p!=null){p.paused=true;p.autoAccept=false;p.chatConsent.clear();emitPeers();}});}
    public void rememberPeer(String peerId){run(()->{
        P p=peers.get(peerId);if(p==null||p.stablePub.isEmpty())throw new IOException("Device verification not ready");
        remember(p.stablePub,p.name,p.host,"");p.paused=false;p.autoAccept=true;emitPeers();if(host)grantPair(p);else acceptPair(p);
        for(In in:new ArrayList<>(incoming.values()))if(in.peer.equals(p.id)&&in.canAccept&&mayAutoAccept(p,in))acceptIncoming(in,p,false);
    });}
    public void create(String server,String name){run(()->{
        String b=normalizeBase(server);begin(b,name,true,true);secret=RoomCrypto.id();makeRoom();
        connect(obj("t","create","v",4,"room",room,"name",deviceName));
    });}
    public void join(String invitation,String name,boolean remember){run(()->{
        String[] v=parseInvite(invitation);begin(v[0],name,false,remember);secret=v[1];makeRoom();
        JSONObject first=obj("t","join","v",4,"room",room,"name",deviceName,"resume",true);
        if(remember&&device!=null)first.put("devicePub",device.pub);connect(first);
    });}
    public void joinShort(String server,String code,String pin,String name,boolean remember){run(()->{
        String b=normalizeBase(server);String c=code.trim().toUpperCase(Locale.US).replace("-","").replace(" ","");
        if(!c.matches("[0-9A-HJKMNP-TV-Z]{4}")||!pin.matches("[0-9]{4}"))throw new IOException("Enter room code and 4-digit PIN");
        begin(b,name,false,remember);guest=new Guest(RoomCrypto.ephemeral());JSONObject first=obj("t","join-short","v",4,"code",c,"pin",pin,"pub",RoomCrypto.pub(guest.local.getPublic()),"name",deviceName,"resume",true);
        if(remember&&device!=null)first.put("devicePub",device.pub);connect(first);
    });}
    public void joinNearby(String server,String ticket,String name,boolean remember){run(()->{
        String b=normalizeBase(server);
        if(!b.startsWith("http://")||!NearbyDiscovery.ticket(ticket))throw new IOException("Nearby invitation expired. Scan again.");
        begin(b,name,false,remember);guest=new Guest(RoomCrypto.ephemeral());guest.nearby=true;
        JSONObject first=obj("t","join-nearby","v",4,"ticket",ticket,"pub",RoomCrypto.pub(guest.local.getPublic()),"name",deviceName,"resume",true);
        if(remember&&device!=null)first.put("devicePub",device.pub);connect(first);
    });}
    public void joinTrusted(String fingerprint,String pin,String name){run(()->{
        Remembered saved=null;for(Remembered r:trust.values())if(r.id.equals(fingerprint)&&r.host&&handleValid(r.handle)){if(saved==null||r.base.equals(ONLINE))saved=r;}
        joinTrustedInternal(saved,pin,name);
    });}
    public void joinTrusted(Remembered selected,String pin,String name){run(()->{
        Remembered saved=selected==null?null:trust.get(trustKey(selected.id,true,selected.base));
        if(saved==null||!saved.handle.equals(selected.handle))throw new IOException("Remembered host changed. Select again.");
        joinTrustedInternal(saved,pin,name);
    });}
    private void joinTrustedInternal(Remembered saved,String pin,String name)throws Exception{
        if(saved==null||!saved.host||!handleValid(saved.handle)||device==null||!pin.matches("[0-9]{4}"))throw new IOException("Remembered host or PIN invalid");
        begin(normalizeBase(saved.base),name,false,true);guest=new Guest(RoomCrypto.ephemeral());guest.trusted=saved;
        connect(obj("t","join-trusted","v",4,"handle",saved.handle,"pin",pin,"pub",RoomCrypto.pub(guest.local.getPublic()),"name",deviceName,"resume",true));
    }
    private void begin(String origin,String name,boolean isHost,boolean remember) throws Exception {
        reset(true,"Disconnected");setDeviceName(name);host=isHost;rememberJoin=remember;base=origin;lan=base.startsWith("http:");relayLimit=lan?LAN_LIMIT:ONLINE_LIMIT;
        http=makeHttp(base);onlineError="";state("Connecting");
        // Keep online connection startup fast; offline/online limits are
        // conservative until the /config response confirms them.
        final int g=generation;
        http.newCall(new Request.Builder().url(base+"/config").get().build()).enqueue(new Callback(){
            @Override public void onFailure(Call c,IOException e){}
            @Override public void onResponse(Call c,Response r){try(Response response=r){
                if(!response.isSuccessful()||response.body()==null)return;JSONObject conf=new JSONObject(response.peekBody(1024).string());
                run(()->{if(g==generation){long v=conf.optLong("relayFileLimit",relayLimit);if(v>0)relayLimit=Math.min(relayLimit,v);}});
            }catch(Exception ignored){}}
        });
    }
    private void makeRoom() throws Exception {
        room=RoomCrypto.room(secret);ephemeral=RoomCrypto.ephemeral();epub=RoomCrypto.pub(ephemeral.getPublic());localProof="";
    }
    private void connect(JSONObject first){
        final int g=generation;String url=(base.startsWith("https:")?"wss:":"ws:")+base.substring(base.indexOf("//"))+"/ws";
        Request request=new Request.Builder().url(url).header("Origin",base).build();
        socket=http.newWebSocket(request,new WebSocketListener(){
            @Override public void onOpen(WebSocket ws,Response r){run(()->{if(g==generation&&socket==ws)ws.send(first.toString());else ws.cancel();});}
            @Override public void onMessage(WebSocket ws,String body){if(body.length()>100000){ws.cancel();return;}if(!enqueueInbound(()->{if(g==generation&&socket==ws)handleServer(new JSONObject(body));}))ws.cancel();}
            @Override public void onMessage(WebSocket ws,ByteString body){if(body.size()>24+49+RoomCrypto.CHUNK){ws.cancel();return;}byte[] raw=body.toByteArray();if(!enqueueInbound(()->{if(g==generation&&socket==ws)binary(raw);}))ws.cancel();}
            @Override public void onClosing(WebSocket ws,int code,String reason){ws.close(1000,null);}
            @Override public void onClosed(WebSocket ws,int code,String reason){run(()->{if(g==generation&&socket==ws)disconnected();});}
            @Override public void onFailure(WebSocket ws,Throwable t,Response r){run(()->{if(g==generation&&socket==ws)disconnected();});}
        });
        serial.schedule(()->{if(g==generation&&!connected&&socket!=null&&pendingId.isEmpty()){socket.cancel();disconnected();}},55,TimeUnit.SECONDS);
    }
    private void send(JSONObject msg) throws IOException {WebSocket ws=socket;if(ws==null||!ws.send(msg.toString()))throw new IOException("Room disconnected");}
    private void send(String type,String to,Object payload)throws IOException{
        JSONObject msg=obj("t",type);try{if(to!=null)msg.put("to",to);if(payload!=null)msg.put("payload",payload);}catch(Exception e){throw new IOException("Invalid room message");}send(msg);
    }
    private void packet(P p,JSONObject data)throws Exception {
        if(p.key==null||!connected)throw new IOException("Device not ready");
        send("relay",p.id,RoomCrypto.pack(p.key,room,me,p.id,data.toString()));
    }
    private P peer(String id)throws IOException{if(!peerValid(id)||id.equals(me))throw new IOException("Invalid peer");P p=peers.get(id);if(p==null){if(peers.size()>=7)throw new IOException("Room full");p=new P(id);peers.put(id,p);}return p;}
    private void announce(P p)throws Exception {
        if(!p.announced&&ephemeral!=null&&!me.isEmpty()){
            p.announced=true;if(localProof.isEmpty())localProof=RoomCrypto.proof(secret,room,me,epub);
            send("key",p.id,obj("pub",epub,"proof",localProof,"maxReceive",MAX_DISK,"rtc",RtcLink.available(context)));
        }
    }
    private void reset(boolean tell,String finalState){
        if(tell&&!host&&reconnecting&&!resumeToken.isEmpty()&&!resumePeer.isEmpty()&&!room.isEmpty())cancelReservation(base,room,resumePeer,resumeToken);
        generation++;connected=false;reconnecting=false;trustPin="";if(pingWatchdog!=null)pingWatchdog.cancel(false);pingWatchdog=null;
        WebSocket ws=socket;socket=null;
        if(ws!=null){if(tell)ws.send(obj("t","leave").toString());ws.close(1000,null);}
        if(http!=null){OkHttpClient old=http;http=null;releaseHttp(old,tell);}
        stopTransfers("Connection ended");pending.clear();closeAllRtc();peers.clear();seen.clear();completed.clear();deniedTrust.clear();
        guest=null;pendingId=pendingHost=resumeToken=resumePeer=secret=room=me=epub=localProof="";ephemeral=null;host=false;
        emitRequests();emitPeers();state(finalState);
    }
    private void releaseHttp(OkHttpClient client,boolean giveLeaveTime){
        if(giveLeaveTime&&!closed){
            serial.schedule(()->{client.dispatcher().cancelAll();client.connectionPool().evictAll();client.dispatcher().executorService().shutdown();},1,TimeUnit.SECONDS);
        }else{client.dispatcher().cancelAll();client.connectionPool().evictAll();client.dispatcher().executorService().shutdown();}
    }
    private void cancelReservation(String origin,String rid,String oldPeer,String token){
        // Guest explicitly left while disconnected. Best-effort revocation of
        // the one-time resume credential; its five minute expiry is fallback.
        try{
            OkHttpClient c=makeHttp(origin);String url=(origin.startsWith("https:")?"wss:":"ws:")+origin.substring(origin.indexOf("//"))+"/ws";
            c.newWebSocket(new Request.Builder().url(url).header("Origin",origin).build(),new WebSocketListener(){
                @Override public void onOpen(WebSocket w,Response response){w.send(obj("t","resume-cancel","v",4,"room",rid,"peer",oldPeer,"token",token).toString());w.close(1000,null);}
                @Override public void onClosed(WebSocket w,int code,String reason){c.connectionPool().evictAll();c.dispatcher().executorService().shutdown();}
                @Override public void onFailure(WebSocket w,Throwable error,Response response){c.connectionPool().evictAll();c.dispatcher().executorService().shutdown();}
            });
        }catch(Exception ignored){}
    }
    public void leave(){run(()->reset(true,"Disconnected"));}
    public void refresh(){run(()->{if(connected){send(obj("t","ping"));if(pingWatchdog!=null)pingWatchdog.cancel(false);final int g=generation;final WebSocket w=socket;pingWatchdog=serial.schedule(()->{if(g==generation&&connected&&socket==w){socket=null;w.cancel();disconnected();}},10,TimeUnit.SECONDS);}else if(reconnecting&&socket==null)attemptResume();else post(()->listener.onState(state));});}
    public void shutdown(){if(closed)return;closed=true;serial.execute(()->{reset(true,"Disconnected");uploads.shutdownNow();chunkPreparation.shutdownNow();serial.shutdown();});}
    @Override public void close(){shutdown();}
    private void disconnected(){
        socket=null;if(http!=null){releaseHttp(http,false);http=null;}if(pingWatchdog!=null)pingWatchdog.cancel(false);pingWatchdog=null;
        if(!host&&!resumeToken.isEmpty()&&!resumePeer.isEmpty()&&!secret.isEmpty()){
            if(!reconnecting){reconnecting=true;reconnectAttempts=0;reconnectDeadline=System.nanoTime()+TimeUnit.MINUTES.toNanos(5);}
            connected=false;stopTransfers("Connection interrupted; resend after reconnecting");closeAllRtc();peers.clear();pending.clear();completed.clear();seen.clear();emitPeers();emitRequests();state("Reconnecting");
            int delay=Math.min(15,1<<Math.min(reconnectAttempts,4));final int g=++generation;
            serial.schedule(()->{if(g==generation&&reconnecting)try{attemptResume();}catch(Exception e){disconnected();}},delay,TimeUnit.SECONDS);return;
        }
        String message=onlineError.isEmpty()?"Room disconnected. Create or join again.":onlineError;
        reset(false,"Disconnected");error(message);
    }
    private void attemptResume()throws Exception{
        if(!reconnecting||socket!=null)return;
        if(System.nanoTime()>=reconnectDeadline){reset(false,"Disconnected");error("Reconnection expired. Join again.");return;}
        reconnectAttempts++;generation++;makeRoom();me="";pendingId="";guest=null;
        http=makeHttp(base);connect(obj("t","resume","v",4,"room",room,"peer",resumePeer,"token",resumeToken));
        final int g=generation;serial.schedule(()->{if(g==generation&&reconnecting){WebSocket w=socket;socket=null;if(w!=null)w.cancel();disconnected();}},30,TimeUnit.SECONDS);
    }
    private void handleServer(JSONObject d)throws Exception {
        String type=d.optString("t"),from=d.optString("from");JSONObject payload=d.optJSONObject("payload");
        switch(type){
            case "welcome":{
                String id=d.optString("id");if(!peerValid(id)||ephemeral==null||room.isEmpty()){reset(false,"Disconnected");error("Pairing was not verified");return;}
                me=id;host=d.optBoolean("host");connected=true;reconnecting=false;pendingId="";guest=null;
                if(!host&&d.optString("resumeToken").matches("[A-Za-z0-9_-]{43}")){resumeToken=d.optString("resumeToken");resumePeer=id;}
                state("Connected");final String invitation=invite();final boolean h=host;post(()->listener.onRoom(invitation,h));
                if(host){requestCode();registerTrusted();}break;
            }
            case "pong":if(pingWatchdog!=null)pingWatchdog.cancel(false);pingWatchdog=null;break;
            case "pending":
                pendingId=d.optString("id");if(!peerValid(pendingId))throw new IOException("Invalid pending peer");
                state("Pending approval");
                if(guest!=null&&guest.nearby&&(!d.optBoolean("nearby")||!d.optBoolean("short"))){reset(true,"Disconnected");error("Nearby protocol unavailable. Scan again.");return;}
                if(guest!=null&&guest.trusted!=null&&!d.optBoolean("trusted")){reset(true,"Disconnected");error("Remembered-host protocol unavailable. Scan a new invitation.");return;}
                if(guest!=null&&d.optBoolean("short")){
                    guest.id=pendingId;guest.room=d.optString("room");guest.host=d.optString("hostId");
                    if(!handleValid(guest.room)||!peerValid(guest.host))throw new IOException("Invalid short pairing");
                    pendingHost=guest.host;
                }break;
            case "short-code":{
                String code=d.optString("code"),pin=d.optString("pin");int age=d.optInt("expiresIn");
                if(code.matches("[0-9A-HJKMNP-TV-Z]{4}")&&pin.matches("[0-9]{4}")&&age>0){post(()->listener.onShortCode(code,pin,age));}
                break;
            }
            case "trusted-pin":{
                String pin=d.optString("pin");if(pin.matches("[0-9]{4}")){trustPin=pin;post(()->listener.onTrustedPin(pin));}break;
            }
            case "trusted-challenge":{
                if(guest==null||guest.trusted==null||device==null)return;JSONObject c=d.optJSONObject("challenge");
                if(c==null||!guest.trusted.handle.equals(c.optString("room"))||!RoomCrypto.pub(guest.local.getPublic()).equals(c.optString("pair")))throw new IOException("Invalid remembered host challenge");
                // Only sign the bounded, current connection challenge.
                if(!guest.serverChallengeNonce.isEmpty())return;guest.serverChallengeNonce=c.optString("nonce");
                send(obj("t","trusted-auth","signature",device.sign(c)));break;
            }
            case "error":{
                String reason=d.optString("message","Room error");
                if(!connected){onlineError=reason;reset(false,"Disconnected");}
                error(reason);break;
            }
            case "resume-rejected":reset(false,"Disconnected");error("Previous room unavailable. Join again.");break;
            case "ended":reset(false,"Disconnected");error("Room ended or invitation declined");break;
            case "request":if(host)onRequest(d);break;
            case "pending-gone":{Pending lost=pending.remove(d.optString("id"));emitRequests();if(host&&lost!=null&&lost.shortPair&&!lost.trusted&&!lost.nearby)requestCode();break;}
            case "trust-challenge":if(!host)onChallenge(from,payload);break;
            case "trust-proof":if(host)onProof(from,payload);break;
            case "short-key":if(host)onHostShort(from,payload);else onGuestShort(from,payload);break;
            case "roster":onRoster(d);break;
            case "key":onPeerKey(from,payload);break;
            case "signal":{P p=peers.get(from);if(p!=null&&payload!=null){if(p.rtc!=null)p.rtc.signal(payload);else if(p.key==null&&p.earlySignals.size()<60)p.earlySignals.offer(payload);}break;}
            case "relay":{
                P p=peers.get(from);if(p!=null&&p.key!=null){
                    Object value=d.opt("payload");if(value instanceof String){
                        JSONObject plaintext=new JSONObject(RoomCrypto.unpack(p.key,room,from,me,(String)value));onPacket(p,plaintext,"relay");
                    }
                }break;
            }
            case "limited":for(T t:new ArrayList<>(outgoing.values()))if(t.peer.equals(d.optString("to")))failOutgoing(t,"Relay capacity reached");break;
            default:break;
        }
    }
    public void requestShortCode(){run(this::requestCode);}
    public void rotateTrustedPin(){run(()->{if(host&&connected)send(obj("t","trusted-pin-rotate"));});}
    private void requestCode()throws IOException{if(host&&connected)send(obj("t","short-create"));}
    private void registerTrusted(){
        if(!host||!connected)return;
        try{JSONArray pairs=new JSONArray();for(Remembered r:trust.values())if(!r.host&&r.base.equals(base)&&handleValid(r.handle))pairs.put(obj("handle",r.handle,"guestPub",r.pub));send(obj("t","trusted-register","payload",obj("pairs",pairs)));}
        catch(Exception ignored){}
    }
    private JSONObject challenge(String hostId,String guestId,String pairing){JSONObject c=obj("room",room,"host",hostId,"guest",guestId,"nonce",RoomCrypto.id());try{if(pairing!=null)c.put("pair",pairing);}catch(Exception e){throw new IllegalArgumentException(e);}return c;}
    private void onRequest(JSONObject d)throws Exception {
        String id=d.optString("id");if(!peerValid(id)||pending.size()>=7)return;
        Pending p=new Pending(id,cleanName(d.optString("name")),d.optString("devicePub"));
        p.shortPair=d.optBoolean("short");p.trusted=d.optBoolean("trusted");p.nearby=d.optBoolean("nearby");p.handle=d.optString("handle");
        pending.put(id,p);
        if(p.shortPair){
            p.pub=d.optString("pub");p.local=RoomCrypto.ephemeral();
            RoomCrypto.ShortKey pair=RoomCrypto.shortKey(p.local,p.pub,room,me,id,RoomCrypto.pub(p.local.getPublic()),p.pub);
            p.key=pair.key;p.sas=pair.sas;
            if(!p.trusted)send("short-key",id,obj("pub",RoomCrypto.pub(p.local.getPublic())));
        }
        if(p.trusted){
            Remembered known=null;for(Remembered r:trust.values())if(!r.host&&r.base.equals(base)&&r.handle.equals(p.handle)&&r.pub.equals(p.devicePub)){known=r;break;}
            if(known==null){send("deny",id,null);pending.remove(id);return;}
        }
        if(pubValid(p.devicePub)){
            p.challenge=challenge(me,id,p.shortPair?p.pub:null);send("trust-challenge",id,p.challenge);
        }else if(p.trusted){send("deny",id,null);pending.remove(id);return;}
        emitRequests();
    }
    private void onChallenge(String from,JSONObject c)throws Exception {
        if(!rememberJoin||device==null||pendingId.isEmpty()||c==null||!pendingId.equals(c.optString("guest"))||
                !from.equals(c.optString("host"))||!c.optString("room").equals(guest==null?room:guest.room))return;
        if(guest!=null){if(!RoomCrypto.pub(guest.local.getPublic()).equals(c.optString("pair"))||!from.equals(guest.host))return;}
        else if(c.has("pair"))return;
        pendingHost=from;send("trust-proof",from,obj("challenge",c,"signature",device.sign(c)));
    }
    private void onProof(String from,JSONObject payload)throws Exception{
        Pending p=pending.get(from);if(p==null||p.challenge==null||payload==null||!matching(p.challenge,payload.optJSONObject("challenge"))
                ||!NativeIdentity.verify(p.devicePub,p.challenge,payload.optString("signature"))){if(p!=null&&p.trusted)denyInternal(from);return;}
        p.verified=true;String fingerprint=RoomCrypto.fingerprint(p.devicePub);Remembered r=lookup(fingerprint,false);
        p.remembered=rememberedAny(fingerprint)!=null;
        if(p.trusted){
            if(r==null||!r.handle.equals(p.handle)||device==null){denyInternal(from);return;}
            // Pin the host's stable signing key to this fresh short-pair ECDH key.
            String localPub=RoomCrypto.pub(p.local.getPublic());JSONObject c=challenge(me,p.id,localPub);
            send("short-key",p.id,obj("pub",localPub,"hostPub",device.pub,"challenge",c,"signature",device.sign(c)));
            if(autoAcceptJoins)approveInternal(p,true);else emitRequests();
        }else if(p.remembered&&autoAcceptJoins){approveInternal(p,true);}
        else emitRequests();
    }
    public void approve(String peerId,boolean remember){run(()->{Pending p=pending.get(peerId);if(p!=null){if(p.trusted&&!p.verified)return;if(remember&&!p.verified&&pubValid(p.devicePub))throw new IOException("Wait for device verification or approve once");approveInternal(p,remember);}});}
    private void approveInternal(Pending p,boolean remember)throws Exception{
        if(!host||p.sent)return;p.wantRemember=remember&&p.verified;
        if(p.wantRemember)remember(p.devicePub,p.name,false,"");
        if(p.shortPair){
            p.nonce=RoomCrypto.id();p.sent=true;
            send("short-key",p.id,obj("wrapped",RoomCrypto.pack(p.key,room,me,p.id,obj("secret",secret,"nonce",p.nonce).toString())));
            emitRequests();
        }else {send("approve",p.id,null);pending.remove(p.id);emitRequests();}
    }
    public void deny(String id){run(()->denyInternal(id));}
    private void denyInternal(String id)throws IOException{
        if(host){Pending p=pending.remove(id);send("deny",id,null);emitRequests();if(p!=null&&p.shortPair&&!p.trusted&&!p.nearby)requestCode();}
    }
    public void kick(String id){run(()->{if(host&&peerValid(id))send("kick",id,null);});}
    public void confirmShort(boolean yes){run(()->{
        if(guest==null)return;if(!yes){reset(true,"Disconnected");return;}
        if(guest.trusted!=null||guest.key==null)return;guest.confirmed=true;finishShortGuest();
    });}
    private void onHostShort(String from,JSONObject payload)throws Exception{
        Pending p=pending.get(from);if(p==null||!p.sent||payload==null)return;
        String ready=payload.optString("ready");if(ready.isEmpty())return;
        JSONObject json=new JSONObject(RoomCrypto.unpack(p.key,room,p.id,me,ready));
        if(!p.nonce.equals(json.optString("nonce")))throw new IOException("Short pairing verification failed");
        if(p.trusted){Remembered r=lookup(RoomCrypto.fingerprint(p.devicePub),false);if(r==null||r.host||!r.base.equals(base)||!r.handle.equals(p.handle)){denyInternal(p.id);return;}}
        send("approve",p.id,null);pending.remove(p.id);emitRequests();if(!p.trusted&&!p.nearby)requestCode();
    }
    private void onGuestShort(String from,JSONObject payload)throws Exception{
        Guest g=guest;if(g==null||!from.equals(g.host)||payload==null)return;String pub=payload.optString("pub");
        if(pubValid(pub)&&g.key==null){
            if(g.trusted!=null){
                JSONObject c=payload.optJSONObject("challenge");String stable=payload.optString("hostPub");
                if(!g.trusted.pub.equals(stable)||c==null||!g.room.equals(c.optString("room"))||!g.host.equals(c.optString("host"))||
                        !g.id.equals(c.optString("guest"))||!pub.equals(c.optString("pair"))||!NativeIdentity.verify(stable,c,payload.optString("signature"))){
                    reset(true,"Disconnected");error("Remembered host verification failed");return;
                }
                g.confirmed=true;
            }
            RoomCrypto.ShortKey shortKey=RoomCrypto.shortKey(g.local,pub,g.room,g.host,g.id,pub,RoomCrypto.pub(g.local.getPublic()));g.key=shortKey.key;
            if(g.trusted==null){String sas=shortKey.sas;post(()->listener.onVerification(sas));}
        }
        String wrapped=payload.optString("wrapped");if(!wrapped.isEmpty()&&g.key!=null){g.wrapped=wrapped;finishShortGuest();}
    }
    private void finishShortGuest()throws Exception{
        Guest g=guest;if(g==null||!g.confirmed||g.finished||g.wrapped.isEmpty())return;
        JSONObject data=new JSONObject(RoomCrypto.unpack(g.key,g.room,g.host,g.id,g.wrapped));
        String invite=data.optString("secret"),nonce=data.optString("nonce");
        if(!idValid(nonce)||!RoomCrypto.room(invite).equals(g.room))throw new IOException("Invalid invite");
        g.finished=true;secret=invite;makeRoom();
        send("short-key",g.host,obj("ready",RoomCrypto.pack(g.key,g.room,g.id,g.host,obj("nonce",nonce).toString())));
    }
    private void onRoster(JSONObject d)throws Exception{
        if(!connected)return;JSONArray list=d.optJSONArray("peers");if(list==null||list.length()>8)return;
        Set<String> roster=new HashSet<>();for(int i=0;i<list.length();i++){JSONObject x=list.optJSONObject(i);if(x==null)continue;String id=x.optString("id");if(!peerValid(id)||id.equals(me))continue;roster.add(id);}
        for(String id:new ArrayList<>(peers.keySet()))if(!roster.contains(id)){closeRtc(peers.remove(id));for(T t:new ArrayList<>(outgoing.values()))if(id.equals(t.peer))failOutgoing(t,"Device disconnected");for(In in:new ArrayList<>(incoming.values()))if(id.equals(in.peer))finishIncoming(in,"Device disconnected");}
        for(int i=0;i<list.length();i++){JSONObject x=list.optJSONObject(i);if(x==null)continue;String id=x.optString("id");if(!roster.contains(id))continue;
            P p=peer(id);p.name=cleanName(x.optString("name"));p.host=x.optBoolean("host");pending.remove(id);announce(p);}
        emitRequests();emitPeers();
    }
    private void onPeerKey(String from,JSONObject k)throws Exception{
        if(k==null||!connected)return;P p=peer(from);if(p.key!=null)return;
        String remote=k.optString("pub");p.key=RoomCrypto.peerKey(ephemeral,secret,room,me,p.id,remote,k.optString("proof"));
        p.remotePub=remote;p.supportsRtc=k.optBoolean("rtc");p.maxReceive=Math.max(0,Math.min(MAX_DISK,k.optLong("maxReceive",128*MIB)));announce(p);emitPeers();startRtc(p);
        
        packet(p,obj("t","chat_file_capability","id",RoomCrypto.id()));
        packet(p,obj("t","direct_share_capability","id",RoomCrypto.id()));
        int capGeneration=generation;serial.schedule(()->{if(capGeneration==generation&&peers.get(p.id)==p&&p.key!=null)try{
            packet(p,obj("t","chat_file_capability","id",RoomCrypto.id()));
            packet(p,obj("t","direct_share_capability","id",RoomCrypto.id()));
        }catch(Exception ignored){}},1000,TimeUnit.MILLISECONDS);
        if(host||p.host){p.fileChallenge=challenge(me,p.id,remote);packet(p,obj("t","file-trust-challenge","id",RoomCrypto.id(),"challenge",p.fileChallenge));}
    }
    private void answerFileTrust(P p,JSONObject m)throws Exception{
        JSONObject c=m.optJSONObject("challenge");
        if(device==null||c==null||!room.equals(c.optString("room"))||!p.id.equals(c.optString("host"))||!me.equals(c.optString("guest"))||!epub.equals(c.optString("pair"))||(!host&&(!p.host||!rememberJoin)))return;
        packet(p,obj("t","file-trust-proof","id",RoomCrypto.id(),"challenge",c,"pub",device.pub,"signature",device.sign(c)));
    }
    private void verifyFileTrust(P p,JSONObject m)throws Exception{
        JSONObject c=p.fileChallenge;String pub=m.optString("pub");
        if(c==null||!matching(c,m.optJSONObject("challenge"))||!p.remotePub.equals(c.optString("pair"))||!NativeIdentity.verify(pub,c,m.optString("signature")))return;
        p.fileChallenge=null;p.stablePub=pub;p.fingerprint=RoomCrypto.fingerprint(pub);
        p.autoAccept=rememberedAny(p.fingerprint)!=null&&!deniedTrust.contains(p.fingerprint)&&!p.paused;
        if(p.autoAccept)for(In in:new ArrayList<>(incoming.values()))if(in.peer.equals(p.id)&&in.canAccept&&mayAutoAccept(p,in))acceptIncoming(in,p,false);
        emitPeers();if(host&&p.autoAccept)grantPair(p);else if(!host&&p.host&&rememberJoin)acceptPair(p);
    }
    private void grantPair(P p)throws Exception {
        if(!host||!p.autoAccept||p.fingerprint.isEmpty())return;
        Remembered r=lookup(p.fingerprint,false);String handle=r==null?"":r.handle;
        if(!handleValid(handle)){handle=RoomCrypto.hex(RoomCrypto.random(32));remember(p.stablePub,p.name,false,handle);}
        packet(p,obj("t","trusted-pair","id",RoomCrypto.id(),"handle",handle));registerTrusted();
    }
    private void acceptPair(P p)throws Exception{
        if(host||!p.host||!rememberJoin||p.stablePub.isEmpty()||!handleValid(p.pendingHandle)||deniedTrust.contains(p.fingerprint))return;
        remember(p.stablePub,p.name,true,p.pendingHandle);p.pendingHandle=null;p.autoAccept=!p.paused;
        emitPeers();for(In in:new ArrayList<>(incoming.values()))if(in.peer.equals(p.id)&&in.canAccept&&mayAutoAccept(p,in))acceptIncoming(in,p,false);
    }
    private void startRtc(P p){
        if(!p.supportsRtc||!RtcLink.available(context))return;
        int g=generation;p.rtcStarted=System.nanoTime();
        try{
            p.rtc=new RtcLink(context,me,p.id,me.compareTo(p.id)<0,!lan,new RtcLink.Listener(){
                @Override public void onSignal(JSONObject s){run(()->{if(generation==g&&peers.get(p.id)==p)send("signal",p.id,s);});}
                @Override public void onReady(boolean ready){run(()->{if(generation==g&&peers.get(p.id)==p)emitPeers();});}
                @Override public void onText(String text){if(text.length()>100000)return;if(!enqueueInbound(()->{if(generation==g&&peers.get(p.id)==p)onPacket(p,new JSONObject(RoomCrypto.unpack(p.key,room,p.id,me,text)),"direct");})) {RtcLink link=p.rtc;if(link!=null)link.close();}}
                @Override public void onBinary(byte[] data){if(data.length>49+RoomCrypto.CHUNK)return;if(!enqueueInbound(()->{if(generation==g&&peers.get(p.id)==p)onChunk(p,RoomCrypto.unpackChunk(p.key,room,p.id,me,data),"direct");})) {RtcLink link=p.rtc;if(link!=null)link.close();}}
            });
            p.rtc.start();while(!p.earlySignals.isEmpty())p.rtc.signal(p.earlySignals.poll());
        }catch(Exception e){closeRtc(p);}
    }
    private void closeRtc(P p){if(p!=null&&p.rtc!=null){try{p.rtc.close();}catch(Exception ignored){}p.rtc=null;}}
    private void closeAllRtc(){for(P p:peers.values())closeRtc(p);}
    private boolean direct(P p){RtcLink rtc=p.rtc;return rtc!=null&&rtc.ready();}
    private String routeLabel(String route){return "direct".equals(route)?"Direct (route unverified)":route();}
    private String routeLabel(P p,String route){return "direct".equals(route)&&p.rtc!=null?p.rtc.routeLabel():routeLabel(route);}
    private void packetRoute(P p,JSONObject data,String route)throws Exception {
        if(!"direct".equals(route)){packet(p,data);return;}
        if(!direct(p))throw new IOException("Direct connection closed");
        final String wire=RoomCrypto.pack(p.key,room,me,p.id,data.toString());
        if(!p.rtc.sendText(wire)){
            // Retry bounded control frames asynchronously; never block the
            // protocol executor while waiting for bufferedAmount to drain.
            retryDirect(p,wire,generation,0);
        }
    }
    private void retryDirect(P p,String wire,int g,int attempt){
        if(attempt>=100||g!=generation||!direct(p)||peers.get(p.id)!=p)return;
        serial.schedule(()->{if(g==generation&&direct(p)&&peers.get(p.id)==p&&!p.rtc.sendText(wire))retryDirect(p,wire,g,attempt+1);},50,TimeUnit.MILLISECONDS);
    }
    public void sendText(Collection<String> ids,String text,boolean clipboard){sendMessage(ids,text,clipboard,false,false);}
    public void sendChat(Collection<String> ids,String text,boolean all){sendMessage(ids,text,false,true,all);}
    private void sendMessage(Collection<String> ids,String text,boolean clipboard,boolean chat,boolean all){
        final ArrayList<String> targets=new ArrayList<>(ids==null?Collections.emptyList():ids);
        run(()->{
            if(!connected||text==null||text.trim().isEmpty()||text.length()>(chat?4000:16000))throw new IOException("Select recipients and valid text");
            if(targets.isEmpty())throw new IOException("Select recipients");
            for(String id:targets){P p=peers.get(id);if(p==null||p.key==null)continue;if(outgoing.size()>100)throw new IOException("Too many pending transfers");
                String tid=RoomCrypto.id();T t=new T(p,tid,chat?"Chat":clipboard?"Clipboard":"Text",0,false,false,clipboard,chat,"Sending…");t.text=text;t.chatScope=all?"all":"direct";outgoing.put(t.key,t);emit(t);
                JSONObject data=chat?obj("t","chat","id",tid,"text",text,"scope",all?"all":"direct"):obj("t","text","id",tid,"text",text,"clipboard",clipboard);
                try{packet(p,data);}catch(Exception e){failOutgoing(t,"Send failed");continue;}
                final int g=generation;serial.schedule(()->{if(g==generation&&outgoing.get(t.key)==t)failOutgoing(t,"Delivery not confirmed");},15,TimeUnit.SECONDS);
            }
        });
    }
    private boolean markSeen(String key){
        if(!seen.add(key))return false;while(seen.size()>1000)seen.remove(seen.iterator().next());return true;
    }
    private void onPacket(P p,JSONObject m,String route)throws Exception{
        String id=m.optString("id");if(!idValid(id))return;
        String type=m.optString("t"),key=p.id+":"+id;
        switch(type){
            case "chat_file_capability":p.chatFiles=true;break;
            case "direct_share_capability":if(!p.directShareCapable){p.directShareCapable=true;try{packet(p,obj("t","direct_share_capability","id",RoomCrypto.id()));}catch(Exception ignored){}emitPeers();}break;
            case "file-trust-challenge":answerFileTrust(p,m);break;
            case "file-trust-proof":verifyFileTrust(p,m);break;
            case "trusted-pair":if(!host&&p.host&&rememberJoin&&handleValid(m.optString("handle"))){p.pendingHandle=m.optString("handle");acceptPair(p);}break;
            case "text":
            case "chat":{
                String text=m.optString("text");boolean chat=type.equals("chat"),clip=!chat&&m.optBoolean("clipboard");
                if((chat&&(!Arrays.asList("all","direct").contains(m.optString("scope"))||text.trim().isEmpty()||text.length()>4000))||text.length()>16000)return;
                if(markSeen(key)){T t=new T(p,id,chat?"Chat":clip?"Clipboard":"Text",0,true,false,clip,chat,"Received");t.text=text;t.chatScope=m.optString("scope","direct");t.complete=true;emit(t);post(()->listener.onText(p.name,text,clip,chat));if(clip)post(()->listener.onClipboardText(p.id,text));}
                packet(p,obj("t",chat?"chat_received":"received","id",id));break;
            }
            case "received":
            case "chat_received":{
                T t=outgoing.get(key);if(t!=null&&!t.file){t.complete=true;t.status="Delivered ✓";emit(t);outgoing.remove(key);}break;
            }
            case "offer":{
                long size=m.optLong("size",-1);String name=m.optString("name");
                if(incoming.containsKey(key)||!markSeen(key)||size<0||size>(route.equals("direct")?MAX_DISK:relayLimit)||!route.equals(m.optString("route"))||incoming.size()>=MAX_ACTIVE){
                    packet(p,obj("t","decline","id",id));return;
                }
                In in=new In(p,id,safeFile(name),size);in.route=route;
                in.chatFile=m.optBoolean("chatFile");in.directShare=!in.chatFile&&m.optBoolean("directShare");in.chatScope="all".equals(m.optString("chatScope"))?"all":"direct";
                incoming.put(key,in);emit(in);
                if(mayAutoAccept(p,in))acceptIncoming(in,p,false);
                final int g=generation;serial.schedule(()->{if(g==generation&&incoming.get(key)==in&&!in.accepted){finishIncoming(in,"Offer expired");try{packet(p,obj("t","decline","id",id));}catch(Exception ignored){}}},120,TimeUnit.SECONDS);
                break;
            }
            case "ack":{
                T t=outgoing.get(key);if(t instanceof Out){Out o=(Out)t;int seq=m.optInt("seq",-3);if(o.route.equals(route)||seq==-1&&route.equals("relay")&&o.route.equals(m.optString("dataRoute"))){
                    o.acknowledge(seq);if(seq>=0&&seq<=o.sent){o.bytes=Math.min(o.size,((long)seq+1)*RoomCrypto.CHUNK);}
                }}break;
            }
            case "finish":{
                Integer done=completed.get(key);int seq=m.optInt("seq",-1);
                if(done!=null&&done==seq){packetRoute(p,obj("t","ack","id",id,"seq",seq),route);return;}
                In in=incoming.get(key);if(in==null||!in.accepted||!in.route.equals(route)||seq!=in.seq||in.bytes!=in.size)return;
                try{
                    in.out.close();in.out=null;
                    if(!in.temp.renameTo(in.finalFile))throw new IOException("Cannot finalize file");
                    in.temp=null;in.uri=FileProvider.getUriForFile(context,context.getPackageName()+".files",in.finalFile);
                    in.complete=true;in.canAccept=false;in.status="Received ✓ · "+routeLabel(p,in.route);incoming.remove(key);reservedBytes=Math.max(0,reservedBytes-in.size);completed.put(key,seq);
                    while(completed.size()>1000)completed.remove(completed.keySet().iterator().next());emit(in);refreshSavedFiles();
                    packetRoute(p,obj("t","ack","id",id,"seq",seq),route);
                }catch(Exception e){finishIncoming(in,"Unable to save received file");packet(p,obj("t","cancel","id",id));}
                break;
            }
            case "resume":{
                if(!idValid(m.optString("nonce")))return;String requested=m.optString("route");
                if(!requested.equals("direct")&&!requested.equals("relay"))return;
                JSONObject reply=obj("t","resume_state","id",id,"nonce",m.optString("nonce"),"stage","unknown","next",0,"route",requested);
                In in=incoming.get(key);Integer done=completed.get(key);
                if(done!=null){reply.put("stage","complete");reply.put("next",done);}
                else if(in!=null&&in.accepted&&(!requested.equals("relay")||in.size<=relayLimit)&&(!requested.equals("direct")||direct(p))){
                    in.route=requested;in.lastAck=0;reply.put("stage","receiving");reply.put("next",in.seq);in.status="Resuming · "+routeLabel(p,requested);emit(in);
                }packet(p,reply);break;
            }
            case "resume_state":{T t=outgoing.get(key);if(t instanceof Out)((Out)t).resume(m);break;}
            case "decline":
            case "cancel":{
                T t=outgoing.get(key);if(t!=null)failOutgoing(t,type.equals("decline")?"Declined":"Cancelled");
                In in=incoming.get(key);if(in!=null)finishIncoming(in,"Cancelled");break;
            }
            default:break;
        }
    }
    private void binary(byte[] wire)throws Exception{
        if(wire.length<24+50)return;String from=new String(wire,0,24,java.nio.charset.StandardCharsets.US_ASCII);
        P p=peers.get(from);if(p==null||p.key==null)return;
        onChunk(p,RoomCrypto.unpackChunk(p.key,room,from,me,Arrays.copyOfRange(wire,24,wire.length)),"relay");
    }
    private void onChunk(P p,RoomCrypto.Chunk chunk,String route)throws Exception{
        In in=incoming.get(p.id+":"+chunk.id);
        if(in==null||!in.accepted||!route.equals(in.route))return;
        if(chunk.seq!=in.seq){packetRoute(p,obj("t","ack","id",in.id,"seq",in.seq-1),route);return;}
        int expect=(int)Math.min(RoomCrypto.CHUNK,in.size-in.bytes);
        if(expect<=0||chunk.bytes.length!=expect){finishIncoming(in,"Invalid file chunk");packet(p,obj("t","cancel","id",in.id));return;}
        try{in.out.write(chunk.bytes);}
        catch(IOException e){finishIncoming(in,"Storage write failed");packet(p,obj("t","cancel","id",in.id));return;}
        in.seq++;in.bytes+=chunk.bytes.length;
        long now=System.nanoTime();
        if(in.seq%ACK_EVERY==0||in.bytes==in.size||now-in.lastAck>TimeUnit.MILLISECONDS.toNanos(850)){
            in.lastAck=now;packetRoute(p,obj("t","ack","id",in.id,"seq",in.seq-1),route);
        }
        if(in.bytes==in.size||now-in.lastProgress>TimeUnit.MILLISECONDS.toNanos(150)){in.lastProgress=now;emit(in);}
    }
    private File receiveRoot()throws IOException{File f=new File(context.getFilesDir(),"received");if(!f.isDirectory()&&!f.mkdirs())throw new IOException("Storage unavailable");return f;}
    private void cleanupPartials(){
        File[] staged=context.getCacheDir().listFiles((d,n)->n.startsWith("upload-")&&n.endsWith(".part"));if(staged!=null)for(File f:staged)f.delete();
        try{File root=receiveRoot();File[] dirs=root.listFiles();if(dirs!=null)for(File dir:dirs)if(dir.isDirectory()){File[] parts=dir.listFiles((d,n)->n.equals(PARTIAL));if(parts!=null)for(File part:parts)part.delete();String[] remaining=dir.list();if(remaining!=null&&remaining.length==0)dir.delete();}}
        catch(Exception ignored){}
    }
    private void refreshSavedFiles(){
        try{
            File[] dirs=receiveRoot().listFiles();List<File> files=new ArrayList<>();if(dirs!=null)for(File folder:dirs)if(folder.isDirectory()){
                File[] items=folder.listFiles((d,n)->!n.equals(PARTIAL));if(items!=null)for(File f:items)if(f.isFile())files.add(f);
            }
            files.sort((a,b)->Long.compare(b.lastModified(),a.lastModified()));
            List<Transfer> snapshots=new ArrayList<>();P source=new P("saved");source.name="Saved on this device";
            for(File f:files){
                if(snapshots.size()>=MAX_SAVED)break;
                T t=new T(source,f.getParentFile().getName(),f.getName(),f.length(),true,true,false,false,"Received ✓");
                t.complete=true;t.bytes=t.size;t.uri=FileProvider.getUriForFile(context,context.getPackageName()+".files",f);snapshots.add(new Transfer(t));
            }
            savedSnapshot=Collections.unmodifiableList(snapshots);List<Transfer> result=savedSnapshot;post(()->listener.onSavedFiles(result));
        }catch(Exception ignored){}
    }
    private long diskUsed(File f){long n=0;File[] files=f.listFiles();if(files!=null)for(File c:files){n+=c.isDirectory()?diskUsed(c):c.getName().equals(PARTIAL)?0:c.length();if(n>=MAX_DISK)break;}return n;}
    public void acceptFile(String key,boolean always){run(()->{
        In in=incoming.get(key);if(in==null)return;P p=peers.get(in.peer);if(p!=null)acceptIncoming(in,p,always);
    });}
    private void acceptIncoming(In in,P p,boolean always)throws Exception{
        if(in.complete||in.accepted||!in.canAccept)return;
        boolean grantChat=always&&in.chatFile&&p.key!=null;
        boolean grantNormal=always&&!in.directShare&&!in.chatFile&&autoAcceptFiles&&rememberedAny(p.fingerprint)!=null;
        File root=receiveRoot();if(savedSnapshot.size()+incoming.values().stream().filter(v->v.accepted).count()>=MAX_SAVED||in.size+reservedBytes+diskUsed(root)>MAX_DISK||in.size+reservedBytes+32*MIB>root.getUsableSpace()){
            in.status="Not enough app storage. Export and delete older files.";emit(in);return;
        }
        File folder=new File(root,RoomCrypto.id());if(!folder.mkdir())throw new IOException("Storage unavailable");
        in.temp=new File(folder,PARTIAL);in.finalFile=new File(folder,in.name);
        // The temp and completed path must differ even for a hostile filename.
        if(in.temp.equals(in.finalFile))in.finalFile=new File(folder,"received-"+in.name);
        try{in.out=new BufferedOutputStream(new FileOutputStream(in.temp),128*1024);}
        catch(IOException e){folder.delete();in.temp=null;in.finalFile=null;throw e;}
        in.accepted=true;in.canAccept=false;reservedBytes+=in.size;
        if(grantNormal){p.paused=false;p.autoAccept=true;}
        if(grantChat)p.chatConsent.allow(in.chatScope);
        in.status=(mayAutoAccept(p,in)?in.chatFile?"Receiving (session accepted) · ":"Receiving (trusted) · ":"Receiving · ")+routeLabel(p,in.route);emit(in);emitPeers();
        try{packetRoute(p,obj("t","ack","id",in.id,"seq",-1,"dataRoute",in.route),in.route);}
        catch(Exception e){packet(p,obj("t","ack","id",in.id,"seq",-1,"dataRoute",in.route));}
        if(grantNormal||grantChat)for(In next:new ArrayList<>(incoming.values()))if(next!=in&&next.peer.equals(p.id)&&next.canAccept&&next.chatFile==in.chatFile&&mayAutoAccept(p,next))acceptIncoming(next,p,false);
    }
    public void declineFile(String key){run(()->{
        In in=incoming.get(key);if(in==null)return;P p=peers.get(in.peer);finishIncoming(in,"Declined");if(p!=null)packet(p,obj("t","decline","id",in.id));
    });}
    public void cancelTransfer(String key){run(()->{
        T t=outgoing.get(key);if(t!=null){P p=peers.get(t.peer);failOutgoing(t,"Cancelled");if(p!=null)packet(p,obj("t","cancel","id",t.id));}
        In in=incoming.get(key);if(in!=null){P p=peers.get(in.peer);finishIncoming(in,"Cancelled");if(p!=null)packet(p,obj("t","cancel","id",in.id));}
    });}
    /** Delete a completed app-private file only when the user explicitly discards it. */
    public void discardFile(Uri uri){run(()->{
        if(uri==null||!Objects.equals(uri.getAuthority(),context.getPackageName()+".files"))return;
        // Resolve only completed files under the private receive root. Do not
        // depend on a URI delete grant, and never delete an exported copy.
        try{
            File root=receiveRoot().getCanonicalFile();boolean found=false;
            File[] dirs=root.listFiles();
            if(dirs!=null)for(File dir:dirs)if(dir.isDirectory()){
                File[] files=dir.listFiles();
                if(files==null)continue;
                for(File file:files)if(file.isFile()&&!file.getName().equals(PARTIAL)){
                    File canonical=file.getCanonicalFile();
                    if(!canonical.getPath().startsWith(root.getPath()+File.separator))continue;
                    Uri candidate=FileProvider.getUriForFile(context,context.getPackageName()+".files",canonical);
                    if(candidate.equals(uri)){found=true;if(!canonical.delete())throw new IOException("Could not discard the local copy");break;}
                }
                String[] remaining=dir.list();if(remaining!=null&&remaining.length==0)dir.delete();
                if(found)break;
            }
            if(!found)throw new IOException("Local copy no longer exists");
        }catch(Exception e){error("Could not discard the local copy. Refresh and try again.");}
        finally{refreshSavedFiles();}
    });}
    private void finishIncoming(In in,String reason){
        if(in.complete)return;in.complete=true;in.canAccept=false;in.status=reason;incoming.remove(in.key);
        if(in.accepted)reservedBytes=Math.max(0,reservedBytes-in.size);
        try{if(in.out!=null)in.out.close();}catch(IOException ignored){}in.out=null;
        if(in.temp!=null){File folder=in.temp.getParentFile();in.temp.delete();if(folder!=null)folder.delete();}in.temp=null;emit(in);
    }
    private void failOutgoing(T t,String reason){
        if(t.complete)return;if(t instanceof Out)((Out)t).abort(reason);t.complete=true;t.status=reason;outgoing.remove(t.key);emit(t);
    }
    private void stopTransfers(String reason){
        for(In in:new ArrayList<>(incoming.values()))finishIncoming(in,reason);for(T t:new ArrayList<>(outgoing.values()))failOutgoing(t,reason);
    }
    static final class FileInfo {final Uri uri;final String name;final long size;final File staged;
        FileInfo(Uri uri,String name,long size,File staged){this.uri=uri;this.name=name;this.size=size;this.staged=staged;}}
    private FileInfo inspect(Uri uri)throws Exception{
        return inspectSource(context.getContentResolver(),context.getCacheDir(),uri,()->closed);
    }
    /** Resolve the selected content URI without assuming every Photos/gallery provider
     * exposes a filesystem path, a reliable metadata size, or a meaningful filename. */
    static FileInfo inspectSource(ContentResolver resolver,File cache,Uri uri,BooleanSupplier cancelled)throws IOException{
        if(uri==null||!"content".equals(uri.getScheme()))throw new IOException("Choose a file using Android's file picker");
        String name=null,mime=null;long size=-1;
        try(Cursor c=resolver.query(uri,new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE},null,null,null)){
            if(c!=null&&c.moveToFirst()){
                int n=c.getColumnIndex(OpenableColumns.DISPLAY_NAME),s=c.getColumnIndex(OpenableColumns.SIZE);
                if(n>=0&&!c.isNull(n))name=c.getString(n);if(s>=0&&!c.isNull(s))size=c.getLong(s);
            }
        }catch(Exception ignored){}
        try{mime=resolver.getType(uri);if(mime!=null)mime=mime.toLowerCase(Locale.ROOT);}catch(RuntimeException ignored){}
        String extension=null;
        if(mime!=null)extension=MimeTypeMap.getSingleton().getExtensionFromMimeType(mime.toLowerCase(Locale.ROOT));
        boolean media=mime!=null&&(mime.startsWith("image/")||mime.startsWith("video/"));
        if(!media&&name!=null){
            int dot=name.lastIndexOf('.');String guessed=dot<0?null:MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot+1).toLowerCase(Locale.ROOT));
            media=guessed!=null&&(guessed.startsWith("image/")||guessed.startsWith("video/"));
        }
        if(name==null||name.trim().isEmpty()){
            name=media?(mime!=null&&mime.startsWith("video/")?"video":"photo"):"file";
            if(media&&extension!=null)name+="."+extension;
        }
        if(media&&extension!=null&&name.lastIndexOf('.')<0)name+="."+extension;
        name=safeFile(name);
        if(cancelled.getAsBoolean()||Thread.currentThread().isInterrupted())throw new IOException("Cancelled");
        // Keep the original fast streaming path for regular documents with a known size.
        if(!media&&size>0){
            if(size>MAX_DISK)throw new IOException("File exceeds 1 GiB limit");
            return new FileInfo(uri,name,size,null);
        }
        AssetFileDescriptor descriptor=null;
        try{descriptor=resolver.openAssetFileDescriptor(uri,"r");}catch(IOException|RuntimeException ignored){}
        if(descriptor!=null){
            try{
                long length=descriptor.getLength();
                if(length>MAX_DISK)throw new IOException("File exceeds 1 GiB limit");
                if(length>=0&&(size<0||size==length)){
                    if(media&&length==0)throw new IOException("Photo or video is empty. Choose it again.");
                    return new FileInfo(uri,name,length,null);
                }
                // Stream-only providers or conflicting metadata (for example transformed
                // gallery media) are copied once into bounded private temporary storage.
                return stageSource(cache,uri,name,descriptor.createInputStream(),media,cancelled);
            }finally{try{descriptor.close();}catch(IOException ignored){}}
        }
        return stageSource(cache,uri,name,resolver.openInputStream(uri),media,cancelled);
    }
    private static FileInfo stageSource(File cache,Uri uri,String name,InputStream in,boolean media,BooleanSupplier cancelled)throws IOException{
        if(in==null)throw new IOException("File cannot be opened");
        File staged=null;
        try(InputStream source=in){
            staged=File.createTempFile("upload-",".part",cache);
            try(OutputStream out=new BufferedOutputStream(new FileOutputStream(staged))){
            byte[] b=new byte[RoomCrypto.CHUNK];long size=0;int n;
            while((n=source.read(b))!=-1){
                if(Thread.currentThread().isInterrupted()||cancelled.getAsBoolean())throw new IOException("Cancelled");
                if(n==0)continue;size+=n;
                if(size>MAX_DISK||staged.getUsableSpace()<32*MIB)throw new IOException("File too large or storage full");
                out.write(b,0,n);
            }
            if(media&&size==0)throw new IOException("Photo or video is empty. Choose it again.");
            return new FileInfo(uri,name,size,staged);
            }
        }catch(IOException|RuntimeException e){if(staged!=null)staged.delete();throw e;}
    }
    private InputStream open(FileInfo file)throws IOException{
        InputStream src=file.staged!=null?new FileInputStream(file.staged):context.getContentResolver().openInputStream(file.uri);
        if(src==null)throw new IOException("File cannot be opened");return new BufferedInputStream(src,128*1024);
    }
    private static void skip(InputStream stream,long offset)throws IOException{
        while(offset>0){long n=stream.skip(offset);if(n<=0){if(stream.read()<0)throw new IOException("Source file changed");n=1;}offset-=n;}
    }
    private static byte[] readExact(InputStream stream,int len)throws IOException{
        byte[] data=new byte[len];int pos=0;while(pos<len){int n=stream.read(data,pos,len-pos);if(n<0)throw new IOException("Source file changed");if(n==0){int b=stream.read();if(b<0)throw new IOException("Source file changed");data[pos++]=(byte)b;}else pos+=n;}return data;
    }
    private <V> V sync(Callable<V> call)throws Exception{
        try{return serial.submit(call).get(16,TimeUnit.SECONDS);}
        catch(ExecutionException e){if(e.getCause() instanceof Exception)throw (Exception)e.getCause();throw new IOException("Room closed");}
    }
    static final class UploadContext {final Out out;final P peer;final int generation;final String room,me;final WebSocket ws;
        UploadContext(Out out,P peer,int generation,String room,String me,WebSocket ws){this.out=out;this.peer=peer;this.generation=generation;this.room=room;this.me=me;this.ws=ws;}}
    public void sendFile(Collection<String> ids,Uri uri){sendFile(ids,uri,false,false,false);}
    public void sendDirectShareFile(Collection<String> ids,Uri uri){sendFile(ids,uri,false,false,true);}
    public void sendChatFile(Collection<String> ids,Uri uri,boolean all){sendFile(ids,uri,true,all,false);}
    private void sendFile(Collection<String> ids,Uri uri,boolean chatFile,boolean all,boolean directShare){
        List<String> targets=new ArrayList<>(ids==null?Collections.emptyList():ids);if(targets.isEmpty()){error("Select recipients");return;}
        run(()->{
            if(!connected)throw new IOException("Room disconnected");
            if(chatFile)for(String id:targets){P p=peers.get(id);if(p==null||p.key==null||!p.chatFiles)throw new IOException("Update the receiving device to the current DropBridge version before sending chat attachments.");}
            if(directShare)for(String id:targets){P p=peers.get(id);if(p==null||p.key==null||!p.directShareCapable)throw new IOException("Receiver must update to support automatic direct Share; offer normally only after reviewing.");}
            if(((ThreadPoolExecutor)uploads).getQueue().size()>=20)throw new IOException("Too many queued files");
            int g=generation;
            uploads.execute(()->{FileInfo info=null;
                try{info=inspect(uri);for(String id:targets){
                        if(closed||Thread.currentThread().isInterrupted())break;
                        final FileInfo file=info;
                        UploadContext c=sync(()->{
                            if(g!=generation||!connected)return null;P p=peers.get(id);if(p==null||p.key==null||directShare&&!p.directShareCapable)return null;
                            long active=outgoing.values().stream().filter(t->t.file).count();if(active>=MAX_ACTIVE)throw new IOException("Too many active files");
                            Out out=new Out(p,RoomCrypto.id(),file.name,file.size);out.chatFile=chatFile;out.directShare=directShare;out.chatScope=all?"all":"direct";outgoing.put(out.key,out);emit(out);
                            return new UploadContext(out,p,generation,room,me,socket);
                        });
                        if(c!=null)transfer(c,info);
                    }
                }catch(Exception e){error(e.getMessage()==null?"Unable to read file":e.getMessage());}
                finally{if(info!=null&&info.staged!=null)info.staged.delete();}
            });
        });
    }
    private void sendWorker(UploadContext c,JSONObject data,String route)throws Exception{
        if(c.out.cancelled||socket!=c.ws||!connected)throw new IOException("Connection interrupted");
        String wire=RoomCrypto.pack(c.peer.key,c.room,c.me,c.peer.id,data.toString());
        if("direct".equals(route)){
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);while(!c.out.cancelled&&socket==c.ws&&direct(c.peer)){
                RtcLink link=c.peer.rtc;if(link==null)break;long version=link.bufferVersion();
                if(link.sendText(wire))return;if(System.nanoTime()>=until)break;link.awaitBufferChange(version);
            }throw new IOException("Direct channel closed or stalled");
        }
        awaitWritable(c);
        if(!c.ws.send(obj("t","relay","to",c.peer.id,"payload",wire).toString()))throw new IOException("Relay closed");
    }
    private void awaitWritable(UploadContext c)throws Exception{
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
        while(c.ws.queueSize()>(lan?4:1)*1024*1024){if(c.out.cancelled||socket!=c.ws||System.nanoTime()>=until)throw new IOException("Relay stalled");Thread.sleep(20);}
        if(c.out.cancelled||socket!=c.ws)throw new IOException("Connection interrupted");
    }
    private void sendChunkWorker(UploadContext c,int seq,byte[] data)throws Exception{
        sendEncodedChunkWorker(c,RoomCrypto.packChunk(c.peer.key,c.room,c.me,c.peer.id,c.out.id,seq,data));
    }
    private void sendEncodedChunkWorker(UploadContext c,byte[] wire)throws Exception{
        if(c.out.route.equals("direct")){
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);while(!c.out.cancelled&&socket==c.ws&&direct(c.peer)){
                RtcLink link=c.peer.rtc;if(link==null)break;long version=link.bufferVersion();
                if(link.sendBinary(wire))return;if(System.nanoTime()>=until)break;link.awaitBufferChange(version);
            }throw new IOException("Direct channel closed or stalled");
        }
        awaitWritable(c);if(!c.ws.send(ByteString.of(RoomCrypto.concat(RoomCrypto.utf(c.peer.id),wire))))throw new IOException("Relay closed");
    }
    private void transfer(UploadContext c,FileInfo file){
        Out out=c.out;P p=c.peer;
        try{
            boolean localRelay=LanTransferPolicy.preferRelay(lan,file.size,relayLimit,p.maxReceive);
            if(!localRelay&&p.rtc!=null&&!direct(p)){
                long until=p.rtcStarted+TimeUnit.SECONDS.toNanos(file.size>relayLimit?22:13);
                out.status="Checking best connection…";emit(out);
                while(!out.cancelled&&socket==c.ws&&!direct(p)&&System.nanoTime()<until)Thread.sleep(100);
            }
            out.route=localRelay?"relay":direct(p)?"direct":"relay";
            long limit=Math.min(out.route.equals("direct")?MAX_DISK:relayLimit,p.maxReceive);
            if(file.size>limit)throw new IOException("File exceeds receiver/route limit ("+(limit/MIB)+" MiB)");
            out.status="Waiting for acceptance · "+routeLabel(p,out.route);emit(out);
            sendWorker(c,obj("t","offer","id",out.id,"name",file.name,"size",file.size,"route",out.route,"chatFile",out.chatFile,"chatScope",out.chatScope,"directShare",out.directShare),out.route);
            out.awaitAck(-1,120000);int total=(int)((file.size+RoomCrypto.CHUNK-1)/RoomCrypto.CHUNK),seq=0;boolean done=false;
            int retries=0;long lastEmit=0,start=System.nanoTime();
            out.status="Transferring · "+routeLabel(p,out.route);emit(out);
            while(!done){
                try(InputStream stream=open(file)){
                    skip(stream,(long)seq*RoomCrypto.CHUNK);
                    try(ChunkPrefetcher prefetch=(out.route.equals("direct")||localRelay&&out.route.equals("relay"))
                            ?new ChunkPrefetcher(chunkPreparation,stream,file.size,RoomCrypto.CHUNK,seq,
                              (n,data)->RoomCrypto.packChunk(c.peer.key,c.room,c.me,c.peer.id,out.id,n,data),
                              ()->out.cancelled||socket!=c.ws):null) {
                    while(seq<total){
                        if(out.cancelled)throw new IOException(out.status);
                        int window=out.route.equals("direct")?96:lan?64:WINDOW;
                        if(seq-(out.ack+1)>=window)out.awaitAck(Math.min(seq-1,seq-window+ACK_EVERY-1),15000);
                        int len=(int)Math.min(RoomCrypto.CHUNK,file.size-(long)seq*RoomCrypto.CHUNK);
                        if(prefetch!=null) {
                            byte[] wire=prefetch.next(seq);
                            out.sent=seq;sendEncodedChunkWorker(c,wire);
                        } else {
                            out.sent=seq;sendChunkWorker(c,seq,readExact(stream,len));
                        }
                        seq++;
                        long now=System.nanoTime();if(now-lastEmit>TimeUnit.MILLISECONDS.toNanos(150)){lastEmit=now;emit(out);}
                    }
                    if(prefetch!=null)prefetch.checkEnd();
                    else if(stream.read()!=-1)throw new IOException("Source file changed");
                    }
                    if(total>0)out.awaitAck(total-1,15000);
                    out.sent=total;sendWorker(c,obj("t","finish","id",out.id,"seq",total),out.route);out.awaitAck(total,15000);done=true;
                }catch(Exception transferError){
                    if(out.cancelled||socket!=c.ws||retries>=3||transferError.getMessage()!=null&&transferError.getMessage().contains("Source file changed"))throw transferError;
                    retries++;Thread.sleep(500L*retries);
                    String recovery=direct(p)&&retries==1?"direct":"relay";
                    if(recovery.equals("relay")&&file.size>relayLimit){
                        if(!direct(p)){if(retries>=3)throw transferError;continue;}recovery="direct";
                    }
                    out.status="Recovering transfer ("+retries+"/3)…";emit(out);
                    String nonce=RoomCrypto.id();synchronized(out){out.resumeNonce=nonce;out.resumeResponse=null;}
                    sendWorker(c,obj("t","resume","id",out.id,"nonce",nonce,"route",recovery),"relay");
                    JSONObject answer=out.awaitResume(nonce);
                    if(answer.optString("stage").equals("complete")){done=true;continue;}
                    int next=answer.optInt("next",-1);
                    if(!answer.optString("stage").equals("receiving")||!recovery.equals(answer.optString("route"))||next<0||next>total||next>out.sent+1)throw new IOException("Receiver could not resume this transfer");
                    out.route=recovery;seq=next;synchronized(out){out.ack=next-1;out.sent=next-1;out.bytes=Math.min(file.size,(long)next*RoomCrypto.CHUNK);}
                    out.status="Resumed · "+routeLabel(p,recovery);emit(out);
                }
            }
            String rate=String.format(Locale.US,"%.2f MiB/s",file.size/(double)MIB/Math.max(0.001,(System.nanoTime()-start)/1e9));
            run(()->{if(outgoing.get(out.key)==out){outgoing.remove(out.key);out.bytes=out.size;out.complete=true;out.status="Delivered ✓ · "+rate+" · "+routeLabel(p,out.route);emit(out);}});
        }catch(Exception e){
            run(()->{if(outgoing.get(out.key)==out){failOutgoing(out,out.cancelled?out.status:e.getMessage()==null?"File send failed":e.getMessage());if(peers.get(p.id)==p&&connected)try{packet(p,obj("t","cancel","id",out.id));}catch(Exception ignored){}}});
        }
    }
}
