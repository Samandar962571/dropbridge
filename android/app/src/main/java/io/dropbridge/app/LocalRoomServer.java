package io.dropbridge.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.PublicKey;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

/**
 * Private-interface room signaling for Android's Nearby/Offline mode.
 * Wire compatible with server.py v4; ciphertext forwarding only, no file
 * persistence and no internet service. One room, eight seats per host.
 */
public final class LocalRoomServer implements AutoCloseable {
    public static final int PORT = 8766;
    public static final long RELAY_LIMIT = 1024L * 1024 * 1024;
    private static final int MAX_MESSAGE = 96 * 1024;
    private static final int MAX_BINARY = 24 + 21 + 12 + 16 + 48 * 1024;
    private static final int MIN_BINARY = 24 + 21 + 12 + 16 + 1;
    private static final int MAX_PEERS = 8, MAX_CONNECTIONS = 16;
    private static final String SHORT_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final Pattern ROOM = Pattern.compile("[a-f0-9]{64}"),
        PEER = Pattern.compile("[a-f0-9]{24}"), SHORT = Pattern.compile("[0-9A-HJKMNP-TV-Z]{4}"),
        PIN = Pattern.compile("[0-9]{4}"), PUB = Pattern.compile("[A-Za-z0-9_-]{87}"),
        NONCE = Pattern.compile("[A-Za-z0-9_-]{22}"), SIG = Pattern.compile("[A-Za-z0-9_-]{86}"),
        RESUME = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long SECOND = 1_000_000_000L;
    private final Object state = new Object();
    private final Inet4Address address;
    private final int prefix;
    private final boolean suppressRtcForTest;
    private final ServerSocket server;
    private final String base, authority;
    private volatile boolean closed;
    private final Set<Connection> connections = new HashSet<>();
    private final ExecutorService workers = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "DropBridge nearby I/O"); t.setDaemon(true); return t;
    });
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "DropBridge nearby expiry"); t.setDaemon(true); return t;
    });
    private final BytePacer global = new BytePacer(64L * 1024 * 1024, 8L * 1024 * 1024);
    private final Deque<Attempt> shortAttempts = new ArrayDeque<>(), trustedAttempts = new ArrayDeque<>();
    private Room room;
    private DatagramSocket discoveryReceiver,discoveryReply;
    private Room visibleRoom;
    private final Map<String,DiscoveryTicket> discoveryTickets=new HashMap<>();
    private final Deque<Attempt> discoveryAttempts=new ArrayDeque<>();
    private static final class DiscoveryTicket {
        final InetAddress ip;final Room room;final long expiry=now()+45*SECOND;
        DiscoveryTicket(InetAddress ip,Room room){this.ip=ip;this.room=room;}
    }

    public static boolean isPrivateIpv4(String value) {
        if (value == null || !value.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return false;
        try {
            String[] p = value.split("\\.");
            int a=Integer.parseInt(p[0]), b=Integer.parseInt(p[1]), c=Integer.parseInt(p[2]), d=Integer.parseInt(p[3]);
            for (int i=0;i<4;i++) if (!String.valueOf(Integer.parseInt(p[i])).equals(p[i])) return false;
            if (a>255||b>255||c>255||d>255) return false;
            return a==10 || a==172 && b>=16 && b<=31 || a==192 && b==168 || a==169 && b==254;
        } catch (NumberFormatException e) { return false; }
    }

    /** Bind only to an explicit active private IPv4 address, not 0.0.0.0. */
    public LocalRoomServer(String ipv4) throws IOException {
        this(validateLocal(ipv4), PORT, false, false);
    }
    // Package-private integration-test route fixture. Real interfaces and
    // handshake protections remain unchanged, but ICE signaling may be held
    // back to test the client's mandatory LAN-relay fallback.
    LocalRoomServer(String ipv4,boolean suppressRtcForTest) throws IOException {
        this(validateLocal(ipv4),PORT,false,suppressRtcForTest);
    }
    // Test-only loopback constructor; public path never exposes a wildcard.
    LocalRoomServer(Inet4Address ip, int port, boolean testing) throws IOException {
        this(ip,port,testing,false);
    }
    private LocalRoomServer(Inet4Address ip, int port, boolean testing,boolean suppressRtcForTest) throws IOException {
        address = ip;
        this.suppressRtcForTest=suppressRtcForTest;
        if (!testing && !isPrivateIpv4(ip.getHostAddress())) throw new IOException("Private IPv4 address required");
        prefix = testing ? 32 : prefixFor(ip);
        server = new ServerSocket();
        try {
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(address,port),MAX_CONNECTIONS);
        } catch (IOException e) { try { server.close(); } catch (IOException ignored) {} throw e; }
        authority = address.getHostAddress() + ":" + server.getLocalPort();
        base = "http://" + authority;
        workers.execute(this::acceptLoop);
        timer.scheduleAtFixedRate(this::tick,5,5,TimeUnit.SECONDS);
    }
    private static Inet4Address validateLocal(String ip) throws IOException {
        if (!isPrivateIpv4(ip)) throw new IOException("Choose a private LAN interface");
        InetAddress a = InetAddress.getByName(ip);
        if (!(a instanceof Inet4Address) || NetworkInterface.getByInetAddress(a)==null)
            throw new IOException("Address is not assigned to this device");
        return (Inet4Address)a;
    }
    private static int prefixFor(Inet4Address ip) throws IOException {
        NetworkInterface iface = NetworkInterface.getByInetAddress(ip);
        if(iface == null || !iface.isUp()) throw new IOException("LAN interface not active");
        for (InterfaceAddress a:iface.getInterfaceAddresses()) {
            if (ip.equals(a.getAddress())) {
                short n=a.getNetworkPrefixLength();
                // Restrict to private same-subnet clients; a missing/incorrect
                // Android prefix must fail closed, not widen to the Internet.
                if(n<8 || n>32) throw new IOException("Invalid local network prefix");
                return n;
            }
        }
        throw new IOException("Could not identify local network");
    }
    public String baseUrl() { return base; }
    private boolean allowed(InetAddress guest) {
        if (!(guest instanceof Inet4Address)) return false;
        if (address.equals(guest)) return true;
        if (!isPrivateIpv4(guest.getHostAddress())) return false;
        byte[] a=address.getAddress(), b=guest.getAddress();
        for(int i=0;i<prefix;i++) if(((a[i/8]^b[i/8]) & (128 >>> (i%8)))!=0) return false;
        return true;
    }
    /** Advertises only the currently active, explicitly visible LAN room.
     * Origin and approval still validated by the existing short/SAS protocol.
     * UDP offers do not contain the room ID, PIN, stable identity or secret. */
    public boolean setNearbyVisible(boolean visible){
        synchronized(state){
            discoveryTickets.clear();discoveryAttempts.clear();visibleRoom=null;
            if(!visible||closed||room==null){stopDiscovery();return false;}
            try{
                if(discoveryReceiver==null){
                    DatagramSocket receive=new DatagramSocket(null);
                    DatagramSocket reply=null;
                    try{
                        receive.bind(new InetSocketAddress("0.0.0.0",NearbyDiscovery.PORT));
                        reply=new DatagramSocket(new InetSocketAddress(address,0));
                        discoveryReceiver=receive;discoveryReply=reply;
                        DatagramSocket output=reply;
                        workers.execute(()->discoveryLoop(receive,output));
                    }catch(Exception e){
                        receive.close();if(reply!=null)reply.close();discoveryReceiver=null;discoveryReply=null;
                        return false;
                    }
                }
                visibleRoom=room;return true;
            }catch(Exception e){stopDiscovery();return false;}
        }
    }
    private void stopDiscovery(){
        visibleRoom=null;discoveryTickets.clear();discoveryAttempts.clear();
        if(discoveryReceiver!=null)discoveryReceiver.close();
        if(discoveryReply!=null)discoveryReply.close();
        discoveryReceiver=null;discoveryReply=null;
    }
    private void pruneDiscovery(long n){
        discoveryTickets.entrySet().removeIf(e->e.getValue().expiry<=n);
        while(!discoveryAttempts.isEmpty()&&n-discoveryAttempts.peekFirst().at>10*SECOND)discoveryAttempts.removeFirst();
    }
    private void discoveryLoop(DatagramSocket receiver,DatagramSocket reply){
        byte[] raw=new byte[NearbyDiscovery.MAX_PACKET+1];
        while(!closed&&!receiver.isClosed())try{
            DatagramPacket packet=new DatagramPacket(raw,raw.length);receiver.receive(packet);
            InetAddress ip=packet.getAddress();
            if(packet.getPort()<1024||!NearbyDiscovery.sameSubnet(address,ip,prefix))continue;
            JSONObject d=NearbyDiscovery.parse(raw,packet.getOffset(),packet.getLength());
            if(d==null||!NearbyDiscovery.keys(d,"v","t","nonce")||!NearbyDiscovery.version(d)||
                !"query".equals(NearbyDiscovery.string(d,"t"))||!NearbyDiscovery.nonce(NearbyDiscovery.string(d,"nonce")))continue;
            byte[] response;
            synchronized(state){
                if(receiver!=discoveryReceiver||room==null||room!=visibleRoom)continue;
                long n=now();pruneDiscovery(n);
                String source=ip.getHostAddress();int count=0;
                for(Attempt attempt:discoveryAttempts)if(source.equals(attempt.ip))count++;
                if(count>=5||discoveryAttempts.size()>=96||discoveryTickets.size()>=128)continue;
                discoveryAttempts.add(new Attempt(n,source,null));
                String ticket=NearbyDiscovery.token(32);
                discoveryTickets.put(ticket,new DiscoveryTicket(ip,room));
                response=NearbyDiscovery.wire(NearbyDiscovery.message("v",1,"t","offer","nonce",NearbyDiscovery.string(d,"nonce"),"name",room.members.get(room.host).name,"ticket",ticket));
            }
            reply.send(new DatagramPacket(response,response.length,ip,packet.getPort()));
        }catch(IOException e){if(receiver.isClosed())return;}
        catch(Exception ignored){}
    }
    private boolean consumeDiscovery(String ticket,InetAddress ip,Room r){
        if(!NearbyDiscovery.ticket(ticket)||!NearbyDiscovery.sameSubnet(address,ip,prefix)||r==null||r!=visibleRoom)return false;
        pruneDiscovery(now());
        DiscoveryTicket found=discoveryTickets.get(ticket);
        if(found==null||found.room!=r||!found.ip.equals(ip))return false;
        discoveryTickets.remove(ticket);return true;
    }
    private void acceptLoop() {
        while(!closed) {
            Socket socket=null;
            try {
                socket=server.accept();
                socket.setSoTimeout(12000);
                socket.setTcpNoDelay(true);
                if(!allowed(socket.getInetAddress())) { socket.close(); continue; }
                Connection c=new Connection(socket);
                synchronized(state) {
                    if(closed||connections.size()>=MAX_CONNECTIONS) { c.terminate(); continue; }
                    connections.add(c);
                }
                workers.execute(c::serve);
            } catch(IOException|RejectedExecutionException e) {
                if(socket!=null) try { socket.close(); } catch(IOException ignored) {}
                if(closed) return;
            }
        }
    }

    @Override public void close() {
        synchronized(state) {
            if(closed) return;
            closed=true;
            try { server.close(); } catch(IOException ignored) {}
            stopDiscovery();
            for(Connection c:new ArrayList<>(connections)) c.terminate();
            connections.clear(); room=null; shortAttempts.clear(); trustedAttempts.clear();
        }
        timer.shutdownNow();
        workers.shutdownNow();
    }
    private static long now(){ return System.nanoTime(); }
    private static byte[] random(int length){ byte[] b=new byte[length]; RANDOM.nextBytes(b); return b; }
    private static String hex(byte[] bytes){ StringBuilder s=new StringBuilder(bytes.length*2); for(byte b:bytes) s.append(String.format(Locale.ROOT,"%02x",b&255));return s.toString(); }
    private static String url64(byte[] bytes){ return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
    private static byte[] sha(String algorithm,byte[] input) { try {return MessageDigest.getInstance(algorithm).digest(input);} catch(Exception e){throw new IllegalStateException(e);} }
    private static String string(JSONObject o,String k) { Object v=o.opt(k); return v instanceof String?(String)v:null; }
    private static boolean valid(String s,Pattern p){return s!=null&&p.matcher(s).matches();}
    private static JSONObject obj(Object... members) {
        JSONObject o=new JSONObject();
        try { for(int i=0;i<members.length;i+=2) o.put((String)members[i], members[i+1]==null?JSONObject.NULL:members[i+1]); }
        catch(Exception e){ throw new IllegalArgumentException(e); }
        return o;
    }
    private static boolean setEquals(JSONObject o,String... keys) {
        Set<String> found=new HashSet<>(); Iterator<String> it=o.keys(); while(it.hasNext()) found.add(it.next());
        return found.equals(new HashSet<>(Arrays.asList(keys)));
    }
    private static String cleanName(String name) {
        if(name==null) return "Device";
        StringBuilder out=new StringBuilder();
        // Avoid invalid surrogate/control characters while limiting display length.
        for(int i=0;i<name.length() && out.length()<32;) {
            int cp=name.codePointAt(i); i+=Character.charCount(cp);
            if(!Character.isISOControl(cp)&&!(cp>=0xD800&&cp<=0xDFFF)&&out.length()+Character.charCount(cp)<=32) out.appendCodePoint(cp);
        }
        String result=out.toString().trim(); return result.isEmpty()?"Device":result;
    }
    private static final class Frame {final int op; final byte[] data; Frame(int op,byte[] data){this.op=op;this.data=data;} }
    private static final Frame CLOSE=new Frame(8,new byte[0]);
    private static final class Attempt {final long at; final String ip,code; Attempt(long at,String ip,String code){this.at=at;this.ip=ip;this.code=code;} }
    private static final class BytePacer {
        final double rate,burst;double tokens;long updated=now();
        BytePacer(long rate,long burst){this.rate=rate;this.burst=burst;tokens=burst;}
        synchronized long reserve(int bytes,long n){tokens=Math.min(burst,tokens+Math.max(0,n-updated)/1e9*rate)-bytes;updated=n;return (long)(Math.max(0,-tokens/rate)*1e9);}
    }
    private static class Member {
        final Connection conn; final String id,name; final long joined=now();
        boolean approved,shortJoin,shortReady,resumeOk; String devicePub,shortPub;
        JSONObject trustChallenge; byte[] resumeHash;
        Member(Connection conn,String name){this.conn=conn;this.name=cleanName(name);id=hex(random(12));}
    }
    private static final class Away {
        final String name,devicePub;final byte[] hash;final long expiry=now()+300*SECOND;
        Away(Member m){name=m.name;devicePub=m.devicePub;hash=m.resumeHash;}
    }
    private static final class Room {
        final String id,host;final long created=now();
        final Map<String,Member> members=new LinkedHashMap<>(); final Map<String,Away> away=new LinkedHashMap<>();
        String code,pin,trustedPin=fourDigitPin();long shortExpiry,shortCreated,lastTrustedRegister;
        Map<String,String> trustedRoutes=new HashMap<>();
        Room(String id,Member host){this.id=id;this.host=host.id;members.put(host.id,host);}
    }
    private void tick() {
        synchronized(state){
            if(closed)return;
            long n=now();
            for(Connection c:new ArrayList<>(connections)){
                if(c.dead)continue;
                if(n-c.opened>12*SECOND && c.member==null) {c.terminate();continue;}
                if(c.upgraded && n-c.lastPing>15*SECOND){c.lastPing=n;c.enqueue(new Frame(9,new byte[0]));}
                if(c.upgraded && n-c.lastInput>40*SECOND)c.terminate();
            }
            if(room!=null){
                Room r=room;
                if(n-r.created>8*3600*SECOND){remove(r.members.get(r.host),false);return;}
                if(pruneAway(r)) roster(r);
                if(r.shortExpiry<=n) { r.code=null;r.pin=null; }
                for(Member m:new ArrayList<>(r.members.values()))
                    if(!m.approved && n-m.joined>120*SECOND) {m.conn.end(obj("t","error","message","Approval expired. Join again.")); remove(m,false);}
            }
        }
    }
    private boolean pruneAway(Room r) { return r.away.values().removeIf(x->x.expiry<=now()); }
    private void roster(Room r){
        if(room!=r)return;
        JSONArray peers=new JSONArray(),away=new JSONArray();
        for(Member m:r.members.values()) if(m.approved) peers.put(obj("id",m.id,"name",m.name,"host",m.id.equals(r.host)));
        for(Map.Entry<String,Away> a:r.away.entrySet()) away.put(obj("id",a.getKey(),"name",a.getValue().name));
        for(Member m:new ArrayList<>(r.members.values())) if(m.approved) {
            m.conn.send(m.id.equals(r.host)&&away.length()>0?obj("t","roster","peers",peers,"away",away):obj("t","roster","peers",peers));
        }
    }
    private JSONObject welcome(Member m,boolean host) {
        if(m.resumeOk&&!host) {
            String token=url64(random(32)); m.resumeHash=sha("SHA-256",token.getBytes(StandardCharsets.US_ASCII));
            return obj("t","welcome","id",m.id,"host",false,"resumeToken",token,"resumeGrace",300);
        }
        return obj("t","welcome","id",m.id,"host",host);
    }
    private void remove(Member m,boolean suspend){
        Room r=room;
        if(m==null||r==null||r.members.get(m.id)!=m)return;
        r.members.remove(m.id);
        if(m.id.equals(r.host)){
            room=null;stopDiscovery();
            for(Member p:r.members.values()) p.conn.end(obj("t","ended"));
            r.members.clear();r.away.clear();m.conn.end(null);
        }else{
            if(suspend && m.approved && m.resumeHash!=null)r.away.put(m.id,new Away(m));
            Member host=r.members.get(r.host);
            if(host!=null)host.conn.send(obj("t","pending-gone","id",m.id));
            roster(r);
        }
    }
    private static String normalizeCode(String s) {
        if(s==null)return null; s=s.toUpperCase(Locale.ROOT).replace("-","").replace(" ","");
        return valid(s,SHORT)?s:null;
    }
    private boolean attempt(Connection c,String code,boolean trusted){
        Deque<Attempt> attempts=trusted?trustedAttempts:shortAttempts;
        long n=now();String ip=c.socket.getInetAddress().getHostAddress();
        while(!attempts.isEmpty()&&n-attempts.peekFirst().at>60*SECOND)attempts.removeFirst();
        if(attempts.size()>=120)return false;
        int byIp=0,byCode=0;
        for(Attempt a:attempts){if(a.ip.equals(ip))byIp++;if(code!=null&&code.equals(a.code))byCode++;}
        if(byIp>=12||byCode>=(trusted?8:12))return false;
        attempts.addLast(new Attempt(n,ip,code));return true;
    }
    private static String fourDigitPin(){return String.format(Locale.ROOT,"%04d",RANDOM.nextInt(10000));}
    private void createShort(Member m,Room r){
        long n=now();
        if(r.code==null||n-r.shortCreated>=SECOND||r.shortExpiry<=n){
            StringBuilder s=new StringBuilder();
            for(int i=0;i<4;i++)s.append(SHORT_ALPHABET.charAt(RANDOM.nextInt(SHORT_ALPHABET.length())));
            r.code=s.toString();r.pin=fourDigitPin();
            r.shortCreated=n;r.shortExpiry=n+120*SECOND;
        }
        m.conn.send(obj("t","short-code","code",r.code,"pin",r.pin,"expiresIn",Math.max(1,(r.shortExpiry-n)/SECOND)));
    }

    private void first(Connection c,JSONObject d) {
        synchronized(state){
            if(closed||c.dead)return;
            if(c.trustedChallenge!=null){trustedFinish(c,d);return;}
            if(d.optInt("v",-1)!=4){c.reject("New DropBridge version available. Refresh this page.");return;}
            String kind=string(d,"t"),rid=string(d,"room");
            Room r=room;
            if(r!=null)pruneAway(r);
            if("join-trusted".equals(kind)){trustedStart(c,d);return;}
            if("create".equals(kind)){
                // A remote LAN peer cannot claim the host position or open a
                // separate relay room. Only this Android device can create.
                if(!address.equals(c.socket.getInetAddress())||!valid(rid,ROOM)||r!=null){c.reject("Unable to create local room.");return;}
                Member m=new Member(c,string(d,"name"));m.approved=true;c.member=m;room=new Room(rid,m);
                c.send(welcome(m,true));roster(room);return;
            }
            if("resume".equals(kind)||"resume-cancel".equals(kind)){
                if(r==null||!r.id.equals(rid)){c.end(obj("t","resume-rejected","message","Previous room unavailable. Join again."));return;}
                String previous=string(d,"peer"),token=string(d,"token");
                Member active=r.members.get(previous); Away saved=r.away.get(previous);
                byte[] hash=active!=null?active.resumeHash:saved==null?null:saved.hash;
                if(!valid(previous,PEER)||r.host.equals(previous)||!valid(token,RESUME)||hash==null||(active!=null&&!active.approved)||
                        !MessageDigest.isEqual(hash,sha("SHA-256",token.getBytes(StandardCharsets.US_ASCII)))) {
                    c.end(obj("t","resume-rejected","message","Previous room unavailable. Join again."));return;
                }
                r.away.remove(previous);r.members.remove(previous);if(active!=null)active.conn.end(obj("t","ended"));
                if("resume-cancel".equals(kind)){roster(r);c.end(null);return;}
                Member m=new Member(c,active!=null?active.name:saved.name);m.approved=true;m.resumeOk=true;
                m.devicePub=active!=null?active.devicePub:saved.devicePub;
                c.member=m;r.members.put(m.id,m);c.send(welcome(m,false));roster(r);return;
            }
            boolean nearby="join-nearby".equals(kind);
            boolean shortJoin="join-short".equals(kind)||nearby;
            String shortPub=string(d,"pub"), code=normalizeCode(string(d,"code")),pin=string(d,"pin");
            if(nearby){
                try{validatedPoint(shortPub);}catch(Exception e){c.reject("Nearby invitation unavailable. Scan again.");return;}
                if(!consumeDiscovery(string(d,"ticket"),c.socket.getInetAddress(),r)){c.reject("Nearby invitation unavailable or expired. Scan again.");return;}
            }else if(shortJoin){
                if(!attempt(c,code,false)){c.reject("Too many quick joins. Wait a minute.");return;}
                if(r==null||!valid(pin,PIN)||!valid(shortPub,PUB)||code==null||!code.equals(r.code)||!pin.equals(r.pin)||r.shortExpiry<=now()){
                    c.reject("Quick room code or PIN invalid or expired.");return;
                }
            } else if(!"join".equals(kind)||!valid(rid,ROOM)||r==null||!rid.equals(r.id)){c.reject("Room unavailable.");return;}
            admit(c,d,r,shortJoin,shortPub,null,null);
        }
    }
    private void admit(Connection c,JSONObject d,Room r,boolean shortJoin,String shortPub,String handle,String registeredPub){
        if(r.members.size()+r.away.size()>=MAX_PEERS){c.reject("Room full.");return;}
        Member host=r.members.get(r.host);
        Member m=new Member(c,string(d,"name"));
        m.shortJoin=shortJoin;m.resumeOk=Boolean.TRUE.equals(d.opt("resume"));
        String devicePub=registeredPub!=null?registeredPub:string(d,"devicePub");
        if(valid(devicePub,PUB))m.devicePub=devicePub;
        if(shortJoin){m.shortPub=shortPub;if(handle==null&&!"join-nearby".equals(string(d,"t"))){r.code=null;r.pin=null;}}
        c.member=m;r.members.put(m.id,m);
        JSONObject req=obj("t","request","id",m.id,"name",m.name);
        JSONObject pending=shortJoin?obj("t","pending","id",m.id,"room",r.id,"hostId",r.host,"short",true):obj("t","pending","id",m.id);
        try{
            if(shortJoin){req.put("short",true);req.put("pub",shortPub);}
            if("join-nearby".equals(string(d,"t"))){req.put("nearby",true);pending.put("nearby",true);}
            if(m.devicePub!=null)req.put("devicePub",m.devicePub);
            if(handle!=null){req.put("trusted",true);req.put("handle",handle);pending.put("trusted",true);}
        }catch(Exception ignored){}
        c.send(pending);host.conn.send(req);
    }
    private static byte[] canonical(String value,Pattern pattern,int length)throws Exception{
        if(!valid(value,pattern))throw new IOException("Invalid base64");
        byte[] raw=Base64.getUrlDecoder().decode(value);
        if(raw.length!=length||!url64(raw).equals(value))throw new IOException("Invalid base64");
        return raw;
    }
    private static PublicKey validatedPoint(String pub)throws Exception{
        byte[] bytes=canonical(pub,PUB,65);
        if(bytes[0]!=4)throw new IOException("Uncompressed P-256 point required");
        BigInteger x=new BigInteger(1,Arrays.copyOfRange(bytes,1,33)),y=new BigInteger(1,Arrays.copyOfRange(bytes,33,65));
        BigInteger p=new BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff",16);
        BigInteger b=new BigInteger("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b",16);
        if(x.compareTo(p)>=0||y.compareTo(p)>=0||!y.multiply(y).mod(p).equals(x.pow(3).subtract(x.multiply(BigInteger.valueOf(3))).add(b).mod(p)))
            throw new IOException("Invalid curve point");
        AlgorithmParameters parameters=AlgorithmParameters.getInstance("EC");
        parameters.init(new ECGenParameterSpec("secp256r1"));
        return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x,y),parameters.getParameterSpec(ECParameterSpec.class)));
    }
    private static boolean verifyTrusted(String pub,JSONObject challenge,String signature){
        try{
            byte[] raw=canonical(signature,SIG,64);
            byte[] r=new BigInteger(1,Arrays.copyOfRange(raw,0,32)).toByteArray(),s=new BigInteger(1,Arrays.copyOfRange(raw,32,64)).toByteArray();
            ByteArrayOutputStream der=new ByteArrayOutputStream();
            der.write(0x30);der.write(4+r.length+s.length);der.write(2);der.write(r.length);der.write(r);der.write(2);der.write(s.length);der.write(s);
            String transcript="DropBridge/device/v1|"+string(challenge,"room")+"|"+string(challenge,"guest")+"|"+string(challenge,"host")+"|"+string(challenge,"nonce")+"|short|"+string(challenge,"pair");
            Signature verifier=Signature.getInstance("SHA256withECDSA");verifier.initVerify(validatedPoint(pub));
            verifier.update(transcript.getBytes(StandardCharsets.UTF_8));return verifier.verify(der.toByteArray());
        }catch(Exception ignored){return false;}
    }
    private void registerTrusted(Room r,JSONObject payload) {
        if(payload==null||!setEquals(payload,"pairs"))return;
        JSONArray pairs=payload.optJSONArray("pairs");
        if(pairs==null||pairs.length()>100)return;
        Map<String,String> routes=new HashMap<>();
        try {
            for(int i=0;i<pairs.length();i++){
                JSONObject item=pairs.getJSONObject(i);if(!setEquals(item,"handle","guestPub"))return;
                String handle=string(item,"handle"),pub=string(item,"guestPub");
                if(!valid(handle,ROOM)||routes.containsKey(handle))return;
                validatedPoint(pub);routes.put(handle,pub);
            }
        }catch(Exception ignored){return;}
        r.trustedRoutes=routes;
    }
    private static final String TRUST_ERROR="Trusted host unavailable or PIN invalid. Ask the host to open a room and check the PIN.";
    private void trustedStart(Connection c,JSONObject d){
        String handle=string(d,"handle"),pin=string(d,"pin"),pub=string(d,"pub");
        if(!valid(handle,ROOM)||!valid(pin,PIN)||!attempt(c,handle,true)){c.reject(TRUST_ERROR);return;}
        try{validatedPoint(pub);}catch(Exception e){c.reject(TRUST_ERROR);return;}
        c.trustedHello=d;c.trustedChallenge=obj("room",handle,"guest",hex(random(12)),"host",hex(random(12)),"nonce",url64(random(16)),"pair",pub);
        c.send(obj("t","trusted-challenge","challenge",c.trustedChallenge));
    }
    private void trustedFinish(Connection c,JSONObject reply){
        JSONObject hello=c.trustedHello,challenge=c.trustedChallenge;c.trustedHello=null;c.trustedChallenge=null;
        if(!setEquals(reply,"t","signature")||!"trusted-auth".equals(string(reply,"t"))){c.reject(TRUST_ERROR);return;}
        String handle=string(hello,"handle"),guestPub=string(hello,"pub");Room r=room;
        String stablePub=r==null?null:r.trustedRoutes.get(handle);
        // Unknown and known handles follow the same proof and generic-error path.
        boolean verified=verifyTrusted(stablePub==null?guestPub:stablePub,challenge,string(reply,"signature"));
        if(!verified||stablePub==null||
                !MessageDigest.isEqual(r.trustedPin.getBytes(StandardCharsets.US_ASCII),string(hello,"pin").getBytes(StandardCharsets.US_ASCII))){
            c.reject(TRUST_ERROR);return;
        }
        pruneAway(r);
        admit(c,hello,r,true,guestPub,handle,stablePub);
    }

    private void message(Connection c,JSONObject d) throws InterruptedException {
        String t=string(d,"t"),target=string(d,"to");
        Member m=c.member, dest=null;
        Object payload=d.opt("payload");
        synchronized(state){
            Room r=room;if(r==null||m==null||r.members.get(m.id)!=m)return;
            if("leave".equals(t)){c.suspend=false; remove(m,false);c.end(null);return;}
            if("ping".equals(t)&&m.approved){c.send(obj("t","pong"));return;}
            dest=r.members.get(target);
            boolean host=m.id.equals(r.host);
            if("short-key".equals(t)&&m.shortJoin&&!m.approved&&r.host.equals(target)&&dest!=null&&dest.approved&&payload instanceof JSONObject){
                JSONObject p=(JSONObject)payload;String ready=string(p,"ready");
                if(setEquals(p,"ready")&&ready!=null&&ready.length()>0&&ready.length()<=20000){
                    m.shortReady=true;dest.conn.send(obj("t",t,"from",m.id,"payload",payload));
                }return;
            }
            if("trust-challenge".equals(t)&&host&&m.approved&&dest!=null&&!dest.approved&&dest.devicePub!=null&&payload instanceof JSONObject){
                JSONObject p=(JSONObject)payload;
                boolean fields=dest.shortJoin?setEquals(p,"room","host","guest","nonce","pair"):setEquals(p,"room","host","guest","nonce");
                if(fields&&r.id.equals(string(p,"room"))&&m.id.equals(string(p,"host"))&&dest.id.equals(string(p,"guest"))
                        &&Objects.equals(dest.shortPub,string(p,"pair"))&&valid(string(p,"nonce"),NONCE)){
                    dest.trustChallenge=p;dest.conn.send(obj("t",t,"from",m.id,"payload",p));
                }return;
            }
            if("trust-proof".equals(t)&&!m.approved&&m.devicePub!=null&&r.host.equals(target)&&dest!=null&&dest.approved&&payload instanceof JSONObject){
                JSONObject p=(JSONObject)payload,challenge=p.optJSONObject("challenge");
                if(setEquals(p,"challenge","signature")&&challengeMatches(m.trustChallenge,challenge)&&valid(string(p,"signature"),SIG)){
                    m.trustChallenge=null;dest.conn.send(obj("t",t,"from",m.id,"payload",p));
                }return;
            }
            if(!m.approved)return;
            if("short-create".equals(t)&&host){createShort(m,r);return;}
            if("trusted-register".equals(t)&&host){
                if(r.lastTrustedRegister==0||now()-r.lastTrustedRegister>=SECOND/5){
                    r.lastTrustedRegister=now();registerTrusted(r,d.optJSONObject("payload"));
                    m.conn.send(obj("t","trusted-pin","pin",r.trustedPin));
                }
                return;
            }
            if("trusted-pin-rotate".equals(t)&&host){
                String pin;do{pin=fourDigitPin();}while(pin.equals(r.trustedPin));r.trustedPin=pin;
                m.conn.send(obj("t","trusted-pin","pin",pin));return;
            }
            if("short-key".equals(t)&&host&&dest!=null&&dest.shortJoin&&!dest.approved&&payload instanceof JSONObject&&payload.toString().length()<=20000){
                dest.conn.send(obj("t",t,"from",m.id,"payload",payload));return;
            }
            if("kick".equals(t)&&host&&r.away.remove(target)!=null){roster(r);return;}
            if(("approve".equals(t)||"deny".equals(t)||"kick".equals(t))&&host&&dest!=null&&dest!=m){
                if("approve".equals(t)){
                    if(!dest.approved&&(!dest.shortJoin||dest.shortReady)){dest.approved=true;dest.conn.send(welcome(dest,false));roster(r);}
                }else {dest.conn.suspend=false;dest.conn.end(obj("t","ended"));remove(dest,false);}
                return;
            }
            if(dest==null||!dest.approved||dest==m)return;
            if("key".equals(t)||"signal".equals(t)){
                if(suppressRtcForTest&&"signal".equals(t))return;
                if(payload instanceof JSONObject&&payload.toString().length()<=20000)dest.conn.send(obj("t",t,"from",m.id,"payload",payload));
                return;
            }
            if(!"relay".equals(t)||!(payload instanceof String)||((String)payload).length()>90000)return;
        }
        // One ciphertext frame per reader can wait on pacing; bounded
        // per-destination queue closes a stalled receiver instead of dropping.
        pace(c, d.toString().getBytes(StandardCharsets.UTF_8).length);
        synchronized(state){if(current(m,dest))dest.conn.send(obj("t",t,"from",m.id,"payload",payload));}
    }
    private static boolean challengeMatches(JSONObject expected,JSONObject actual){
        if(expected==null||actual==null||expected.length()!=actual.length())return false;
        Iterator<String> it=expected.keys();while(it.hasNext()){String k=it.next();if(!Objects.equals(expected.opt(k),actual.opt(k)))return false;}return true;
    }
    private boolean current(Member a,Member b){return room!=null&&a!=null&&b!=null&&room.members.get(a.id)==a&&room.members.get(b.id)==b&&a.approved&&b.approved;}
    private void pace(Connection c,int bytes)throws InterruptedException{
        long n=now(),wait=Math.max(c.pacer.reserve(bytes,n),global.reserve(bytes,n));
        if(wait>0)TimeUnit.NANOSECONDS.sleep(wait);
    }
    private void binary(Connection c,byte[] b)throws InterruptedException{
        if(b.length<MIN_BINARY||b.length>MAX_BINARY||(b[24]&255)!=0xD2)return;
        String target=new String(b,0,24,StandardCharsets.US_ASCII);if(!valid(target,PEER))return;
        Member m=c.member,d;
        synchronized(state){d=room==null?null:room.members.get(target);if(!current(m,d)||d==m)return;}
        pace(c,b.length);
        synchronized(state){if(current(m,d)){
            byte[] out=b.clone();System.arraycopy(m.id.getBytes(StandardCharsets.US_ASCII),0,out,0,24);d.conn.enqueue(new Frame(2,out));
        }}
    }

    private final class Connection {
        final Socket socket; final long opened=now();
        final BytePacer pacer=new BytePacer(32L*1024*1024,4L*1024*1024);
        final ArrayBlockingQueue<Frame> outbound=new ArrayBlockingQueue<>(80); // ≤ ~7.5 MiB per approved peer
        final Deque<Long> recent=new ArrayDeque<>(), binaryRecent=new ArrayDeque<>();
        volatile long lastInput=opened,lastPing=opened;
        volatile boolean dead,closing,upgraded,suspend=true;
        InputStream in;OutputStream out;Member member; JSONObject trustedHello,trustedChallenge;
        Connection(Socket s){socket=s;}
        void terminate(){
            dead=true;outbound.clear();outbound.offer(CLOSE);
            try{socket.close();}catch(IOException ignored){}
        }
        void enqueue(Frame f){
            if(dead||closing)return;
            if(!outbound.offer(f)){suspend=false;terminate();}
        }
        void send(JSONObject o){enqueue(new Frame(1,o.toString().getBytes(StandardCharsets.UTF_8)));}
        void end(JSONObject finalMessage){
            if(dead||closing)return;
            if(finalMessage!=null)send(finalMessage);
            closing=true;
            if(!outbound.offer(CLOSE))terminate();
        }
        void reject(String error){suspend=false;end(obj("t","error","message",error));}
        void serve(){
            try {
                in=new BufferedInputStream(socket.getInputStream());out=new BufferedOutputStream(socket.getOutputStream());
                if(!httpHandshake())return;
                upgraded=true;socket.setSoTimeout(42000);
                workers.execute(this::writer);
                ByteArrayOutputStream partial=null;int partialOp=0;
                while(!dead&&!closing){
                    Wire w=readWire(in);
                    lastInput=now();
                    // Private LAN binary chunks need more than 250 frames/s at
                    // high throughput. Keep a separate, bounded control budget.
                    Deque<Long> history=(w.op==2||w.op==0)?binaryRecent:recent;
                    int limit=history==binaryRecent?1000:250;
                    long n=now();while(!history.isEmpty()&&n-history.peekFirst()>SECOND)history.removeFirst();
                    if(history.size()>=limit){reject("Message rate limit");break;}history.addLast(n);
                    if(w.op>=8){
                        if(!w.fin||w.data.length>125)throw new IOException("Invalid control frame");
                        if(w.op==8){end(null);break;}
                        if(w.op==9)enqueue(new Frame(10,w.data));
                        else if(w.op!=10)throw new IOException("Invalid control frame");
                        continue;
                    }
                    if(w.op==0){if(partial==null)throw new IOException("Unexpected continuation");
                        if(partial.size()+w.data.length>MAX_MESSAGE)throw new IOException("Oversized message");
                        partial.write(w.data);if(!w.fin)continue;
                        w=new Wire(true,partialOp,partial.toByteArray()); partial=null;
                    } else {
                        if(partial!=null||w.op!=1&&w.op!=2)throw new IOException("Invalid frame");
                        if(!w.fin){partial=new ByteArrayOutputStream();partial.write(w.data);partialOp=w.op;continue;}
                    }
                    if(w.op==1){
                        JSONObject d=new JSONObject(decodeUtf8(w.data));
                        if(member==null)first(this,d);else message(this,d);
                    }else{if(member==null){reject("Room handshake required");break;}binary(this,w.data);}
                }
                // Give the writer time to flush the final reason/close. It
                // cannot hold room state; timeout closes a blocked socket.
                if(closing&&!dead){for(int i=0;i<50&&!dead;i++)Thread.sleep(10);}
            }catch(Exception ignored){}finally{
                terminate();
                synchronized(state){connections.remove(this);remove(member,suspend);}
            }
        }
        void writer(){
            try{
                while(!dead){
                    Frame f=outbound.take();
                    if(dead)return;
                    writeFrame(out,f.op,f.data);out.flush();
                    if(f.op==8)return;
                }
            }catch(Exception ignored){}finally{terminate();}
        }
        boolean httpHandshake()throws IOException{
            String first=readLine(in,2048);if(first==null)return false;
            String[] request=first.split(" ");
            if(request.length!=3||!"GET".equals(request[0])||!"HTTP/1.1".equals(request[2])){plain(400,"Bad request","text/plain");return false;}
            Map<String,String> headers=new HashMap<>();int bytes=first.length();
            for(;;){
                String line=readLine(in,4096);if(line==null)return false;
                bytes+=line.length()+2;if(bytes>8192||headers.size()>40)throw new IOException("Oversized request");
                if(line.isEmpty())break;
                int i=line.indexOf(':');if(i<1)throw new IOException("Malformed header");
                String k=line.substring(0,i).trim().toLowerCase(Locale.ROOT),value=line.substring(i+1).trim();
                if(headers.put(k,value)!=null)throw new IOException("Duplicate header");
            }
            if(!authority.equals(headers.get("host"))){plain(403,"Host not allowed","text/plain");return false;}
            // Reject request bodies and protocol upgrades outside the /ws endpoint.
            if(headers.containsKey("transfer-encoding")||headers.containsKey("content-length")&&!"0".equals(headers.get("content-length"))){plain(400,"Bad request","text/plain");return false;}
            if("/config".equals(request[1])){
                plain(200,obj("stun","","relayFileLimit",RELAY_LIMIT,"lanMode",true).toString(),"application/json");return false;
            }
            if("/health".equals(request[1])){
                synchronized(state){plain(200,obj("ok",true,"rooms",room==null?0:1,"version",BuildConfig.VERSION_NAME).toString(),"application/json");}return false;
            }
            if(!"/ws".equals(request[1])){plain(404,"Open the DropBridge native app to join this local room.","text/plain");return false;}
            String key=headers.get("sec-websocket-key");
            if(!base.equals(headers.get("origin"))||!"websocket".equalsIgnoreCase(headers.get("upgrade"))||
                    !Arrays.stream(headers.getOrDefault("connection","").split(",")).anyMatch(v->v.trim().equalsIgnoreCase("upgrade"))||
                    !"13".equals(headers.get("sec-websocket-version"))||key==null){
                plain(403,"WebSocket upgrade not allowed","text/plain");return false;
            }
            try{if(Base64.getDecoder().decode(key).length!=16)throw new IllegalArgumentException();}catch(IllegalArgumentException e){plain(400,"Invalid WebSocket key","text/plain");return false;}
            String accept=Base64.getEncoder().encodeToString(sha("SHA-1",(key+"258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
            out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "+accept+"\r\n\r\n").getBytes(StandardCharsets.US_ASCII));out.flush();return true;
        }
        void plain(int status,String message,String type)throws IOException{
            byte[] data=message.getBytes(StandardCharsets.UTF_8);
            out.write(("HTTP/1.1 "+status+(status==200?" OK":" Error")+"\r\nContent-Type: "+type+"; charset=utf-8\r\nContent-Length: "+data.length+"\r\nConnection: close\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n\r\n").getBytes(StandardCharsets.US_ASCII));out.write(data);out.flush();
        }
    }
    private static String decodeUtf8(byte[] b)throws IOException{
        return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(b)).toString();
    }
    private static String readLine(InputStream in,int limit)throws IOException{
        ByteArrayOutputStream b=new ByteArrayOutputStream();
        while(b.size()<=limit){
            int v=in.read(); if(v==-1)return null;
            if(v==13){if(in.read()!=10)throw new IOException("Malformed line");return b.toString("US-ASCII");}
            if(v<32||v>126)throw new IOException("Invalid header byte");
            b.write(v);
        }throw new IOException("HTTP line too long");
    }
    private static final class Wire{final boolean fin;final int op;final byte[] data;Wire(boolean f,int op,byte[] d){fin=f;this.op=op;data=d;}}
    private static int readByte(InputStream in)throws IOException{int b=in.read();if(b<0)throw new EOFException();return b;}
    private static byte[] readFully(InputStream in,int n)throws IOException{
        byte[] b=new byte[n];int p=0;while(p<n){int m=in.read(b,p,n-p);if(m<0)throw new EOFException();p+=m;}return b;
    }
    private static Wire readWire(InputStream in)throws IOException{
        int a=readByte(in),b=readByte(in);boolean fin=(a&128)!=0;
        if((a&112)!=0||(b&128)==0)throw new IOException("Unmasked or reserved frame");
        int op=a&15;long length=b&127;
        if(length==126){length=readByte(in)*256+readByte(in);if(length<126)throw new IOException("Bad frame length");}
        else if(length==127){length=0;for(int i=0;i<8;i++){int v=readByte(in);if(i==0&&(v&128)!=0)throw new IOException("Bad frame length");length=(length<<8)|v;}if(length<65536)throw new IOException("Bad frame length");}
        if(length>MAX_MESSAGE||op>=8&&length>125)throw new IOException("WebSocket frame too large");
        byte[] mask=readFully(in,4),data=readFully(in,(int)length);
        for(int i=0;i<data.length;i++)data[i]^=mask[i%4];return new Wire(fin,op,data);
    }
    private static void writeFrame(OutputStream out,int op,byte[] data)throws IOException{
        out.write(128|op);int n=data.length;
        if(n<126)out.write(n);else if(n<=65535){out.write(126);out.write(n>>>8);out.write(n);}
        else {out.write(127);for(int shift=56;shift>=0;shift-=8)out.write((int)(((long)n)>>>shift));}
        out.write(data);
    }
}
