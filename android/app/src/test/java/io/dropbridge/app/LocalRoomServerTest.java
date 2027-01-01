package io.dropbridge.app;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.net.*;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.Assert.*;

/** Real socket integration against the same server bundled in the Android APK. */
public class LocalRoomServerTest {
    private static final OkHttpClient HTTP=new OkHttpClient.Builder().connectTimeout(3,TimeUnit.SECONDS).build();
    private static final String ROOM="ab".repeat(32), UNKNOWN="99".repeat(32);
    private static final String HANDLE="12".repeat(32);

    private LocalRoomServer server()throws Exception{
        return new LocalRoomServer((Inet4Address)InetAddress.getByName("127.0.0.1"),0,true);
    }
    private static JSONObject j(Object... fields)throws Exception{
        JSONObject o=new JSONObject();for(int i=0;i<fields.length;i+=2)o.put((String)fields[i],fields[i+1]);return o;
    }
    private static JSONObject msg(String t,String to,Object payload)throws Exception{return j("t",t,"to",to,"payload",payload);}
    private static JSONObject first(String t)throws Exception{return j("t",t,"v",4,"room",ROOM,"name",t,"resume",true);}
    private static final class Client extends WebSocketListener implements AutoCloseable {
        final BlockingQueue<Object> received=new LinkedBlockingQueue<>();
        final List<JSONObject> history=new CopyOnWriteArrayList<>();
        final CountDownLatch opened=new CountDownLatch(1);
        volatile Throwable failure;
        final WebSocket ws;
        Client(LocalRoomServer server)throws Exception{
            ws=HTTP.newWebSocket(new Request.Builder().url(server.baseUrl().replace("http:","ws:")+"/ws")
                    .header("Origin",server.baseUrl()).build(),this);
            if(!opened.await(4,TimeUnit.SECONDS)||failure!=null){ws.cancel();throw new AssertionError("WebSocket handshake failed",failure);}
        }
        @Override public void onOpen(WebSocket w,Response response){opened.countDown();}
        @Override public void onMessage(WebSocket w,String text){
            try{JSONObject message=new JSONObject(text);history.add(message);received.add(message);}
            catch(Exception error){failure=error;received.add(error);w.cancel();}
        }
        @Override public void onMessage(WebSocket w,ByteString bytes){received.add(bytes.toByteArray());}
        @Override public void onClosing(WebSocket w,int code,String reason){w.close(1000,null);}
        @Override public void onFailure(WebSocket w,Throwable error,Response response){failure=error;received.add(error);opened.countDown();}
        void send(JSONObject message){assertTrue("WebSocket send queued",ws.send(message.toString()));}
        void send(byte[] bytes){assertTrue("WebSocket send queued",ws.send(ByteString.of(bytes)));}
        JSONObject take(String type)throws Exception{
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
            while(System.nanoTime()<end){
                Object x=received.poll(Math.max(1,end-System.nanoTime()),TimeUnit.NANOSECONDS);
                if(x instanceof JSONObject&&type.equals(((JSONObject)x).optString("t")))return (JSONObject)x;
                if(x instanceof Throwable)throw new AssertionError((Throwable)x);
            }
            throw new AssertionError("Missing "+type);
        }
        byte[] bytes()throws Exception{
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
            while(System.nanoTime()<end){
                Object x=received.poll(Math.max(1,end-System.nanoTime()),TimeUnit.NANOSECONDS);
                if(x instanceof byte[])return (byte[])x;
                if(x instanceof Throwable)throw new AssertionError((Throwable)x);
            }
            throw new AssertionError("Missing binary frame");
        }
        void abort(){ws.cancel();}
        @Override public void close(){if(ws!=null)ws.cancel();}
    }
    private static String host(Client c)throws Exception{
        c.send(first("create"));return c.take("welcome").getString("id");
    }
    private static String guest(Client c,Client host,String hostId)throws Exception{
        c.send(first("join"));String id=c.take("pending").getString("id");
        assertEquals(id,host.take("request").getString("id"));host.send(j("t","approve","to",id));
        assertEquals(id,c.take("welcome").getString("id"));return id;
    }

    @Test public void privateInterfacesAndConfigAndOrigin()throws Exception {
        assertTrue(LocalRoomServer.isPrivateIpv4("192.168.4.1"));
        assertTrue(LocalRoomServer.isPrivateIpv4("172.31.1.2"));
        assertTrue(LocalRoomServer.isPrivateIpv4("169.254.2.9"));
        assertFalse(LocalRoomServer.isPrivateIpv4("127.0.0.1"));
        assertFalse(LocalRoomServer.isPrivateIpv4("172.32.0.1"));
        assertFalse(LocalRoomServer.isPrivateIpv4("0.0.0.0"));
        assertFalse(LocalRoomServer.isPrivateIpv4("192.168.01.1"));
        assertFalse(LocalRoomServer.isPrivateIpv4("192.168.256.1"));
        assertFalse(LocalRoomServer.isPrivateIpv4("dropbridge.test"));
        try(LocalRoomServer s=server()){
            try(Response res=HTTP.newCall(new Request.Builder().url(s.baseUrl()+"/config").build()).execute()){
                assertEquals(200,res.code());assertNotNull(res.body());
                JSONObject config=new JSONObject(res.body().string());assertTrue(config.getBoolean("lanMode"));assertEquals(1073741824L,config.getLong("relayFileLimit"));
                assertEquals("",config.getString("stun"));
            }
            try(Response missing=HTTP.newCall(new Request.Builder().url(s.baseUrl()+"/files").build()).execute()){assertEquals(404,missing.code());}
            CountDownLatch rejected=new CountDownLatch(1);final int[] code={0};
            WebSocket invalid=HTTP.newWebSocket(new Request.Builder().url(s.baseUrl().replace("http:","ws:")+"/ws").header("Origin","https://another-origin.example").build(),new WebSocketListener(){
                @Override public void onOpen(WebSocket w,Response response){code[0]=101;rejected.countDown();}
                @Override public void onFailure(WebSocket w,Throwable error,Response response){code[0]=response==null?-1:response.code();rejected.countDown();}
            });
            try{assertTrue(rejected.await(4,TimeUnit.SECONDS));assertEquals("Origin mismatch rejected",403,code[0]);}finally{invalid.cancel();}

        }
    }

    @Test public void approvalAndCiphertextOnlyRelay()throws Exception{
        try(LocalRoomServer s=server();Client h=new Client(s)){
            String hid=host(h);
            // Same guest sends forbidden relay and self-approval, then exits.
            // pending-gone is the ordered processing barrier; this must not
            // race legitimate host approval on another socket.
            try(Client denied=new Client(s)){
                denied.send(first("join"));String gid=denied.take("pending").getString("id");
                assertEquals(gid,h.take("request").getString("id"));
                denied.send(msg("relay",hid,"blocked"));denied.send(j("t","approve","to",gid));denied.send(j("t","leave"));
                assertEquals(gid,h.take("pending-gone").getString("id"));
                for(JSONObject o:h.history)assertNotEquals("relay",o.optString("t"));
            }
            try(Client g=new Client(s)){
                String gid=guest(g,h,hid);
                g.send(msg("key",hid,j("pub","opaque","tag","opaque")));
                assertEquals(gid,h.take("key").getString("from"));
                g.send(msg("relay",hid,"opaque-ciphertext"));
                JSONObject forwarded=h.take("relay");
                assertEquals(gid,forwarded.getString("from"));assertEquals("opaque-ciphertext",forwarded.getString("payload"));
                byte[] frame=new byte[24+21+12+16+48*1024];
                new Random(18).nextBytes(frame);System.arraycopy(hid.getBytes(StandardCharsets.US_ASCII),0,frame,0,24);frame[24]=(byte)0xD2;
                byte[] expected=frame.clone();System.arraycopy(gid.getBytes(StandardCharsets.US_ASCII),0,expected,0,24);
                // 8 MiB of ordered, byte-exact opaque binary relay.
                for(int i=0;i<172;i++){frame[30]=(byte)i;expected[30]=(byte)i;g.send(frame);assertArrayEquals(expected,h.bytes());}
                g.send(j("t","ping"));g.take("pong");
                h.send(j("t","leave"));g.take("ended");
            }
        }
    }

    @Test public void reconnectRotatesCredentialsAndRejectsReplay()throws Exception{
        try(LocalRoomServer s=server();Client h=new Client(s);Client g=new Client(s)){
            String hid=host(h);
            g.send(first("join"));String gid=g.take("pending").getString("id");h.take("request");
            h.send(j("t","approve","to",gid));String token=g.take("welcome").getString("resumeToken");
            g.abort();
            try(Client returning=new Client(s)){
                // Active session may be replaced before the old socket has
                // finished closing; the old token is consumed synchronously.
                returning.send(j("t","resume","v",4,"room",ROOM,"peer",gid,"token",token));
                JSONObject resumed=returning.take("welcome");
                assertNotEquals(gid,resumed.getString("id"));assertNotEquals(token,resumed.getString("resumeToken"));
                try(Client impostor=new Client(s)){
                    impostor.send(j("t","resume","v",4,"room",ROOM,"peer",gid,"token",token));
                    impostor.take("resume-rejected");
                }
                returning.send(msg("relay",hid,"after-resume"));assertEquals("after-resume",h.take("relay").getString("payload"));
                h.send(j("t","kick","to",resumed.getString("id")));returning.take("ended");
            }
        }
    }

    private static KeyPair key()throws Exception{
        KeyPairGenerator g=KeyPairGenerator.getInstance("EC");g.initialize(new ECGenParameterSpec("secp256r1"));return g.generateKeyPair();
    }
    private static String pub(KeyPair pair){
        ECPublicKey p=(ECPublicKey)pair.getPublic();byte[] out=new byte[65];out[0]=4;
        fixed(p.getW().getAffineX().toByteArray(),out,1);fixed(p.getW().getAffineY().toByteArray(),out,33);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(out);
    }
    private static void fixed(byte[] src,byte[] out,int offset){
        int n=Math.min(src.length,32);System.arraycopy(src,src.length-n,out,offset+32-n,n);
    }
    private static String sign(KeyPair pair,JSONObject q)throws Exception{
        String transcript="DropBridge/device/v1|"+q.getString("room")+"|"+q.getString("guest")+"|"+q.getString("host")+"|"+q.getString("nonce")+"|short|"+q.getString("pair");
        Signature signer=Signature.getInstance("SHA256withECDSA");signer.initSign(pair.getPrivate());signer.update(transcript.getBytes(StandardCharsets.UTF_8));
        byte[] der=signer.sign();int pos=2;
        if(der[pos++]!=2)throw new AssertionError();int len=der[pos++]&255;
        byte[] raw=new byte[64];fixed(Arrays.copyOfRange(der,pos,pos+len),raw,0);pos+=len;
        if(der[pos++]!=2)throw new AssertionError();len=der[pos++]&255;fixed(Arrays.copyOfRange(der,pos,pos+len),raw,32);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }
    private static JSONObject quickCode(Client h)throws Exception{h.send(j("t","short-create"));return h.take("short-code");}
    private static void trustedHello(Client guest,String handle,String pin,String ephemeral)throws Exception{
        guest.send(j("t","join-trusted","v",4,"handle",handle,"pin",pin,"pub",ephemeral,"name","guest","resume",true));
    }

    @Test public void trustedPinChecksStableIdentityAndDoesNotEnumerateHosts()throws Exception{
        KeyPair stable=key(),ephemeral=key(),attacker=key();
        try(LocalRoomServer s=server();Client h=new Client(s)){
            String hid=host(h);
            JSONArray pairs=new JSONArray().put(j("handle",HANDLE,"guestPub",pub(stable)));
            h.send(msg("trusted-register",null,j("pairs",pairs)));
            String pin=h.take("trusted-pin").getString("pin");
            String genericError;
            try(Client unknown=new Client(s)){
                trustedHello(unknown,UNKNOWN,pin,pub(ephemeral));
                JSONObject q=unknown.take("trusted-challenge").getJSONObject("challenge");
                assertEquals(UNKNOWN,q.getString("room"));unknown.send(j("t","trusted-auth","signature",sign(ephemeral,q)));
                genericError=unknown.take("error").getString("message");
            }
            try(Client wrong=new Client(s)){
                trustedHello(wrong,HANDLE,pin,pub(ephemeral));
                JSONObject q=wrong.take("trusted-challenge").getJSONObject("challenge");
                wrong.send(j("t","trusted-auth","signature",sign(attacker,q)));
                assertEquals(genericError,wrong.take("error").getString("message"));
            }
            try(Client wrongPin=new Client(s)){
                trustedHello(wrongPin,HANDLE,pin.equals("0000")?"0001":"0000",pub(ephemeral));
                JSONObject q=wrongPin.take("trusted-challenge").getJSONObject("challenge");
                wrongPin.send(j("t","trusted-auth","signature",sign(stable,q)));
                assertEquals(genericError,wrongPin.take("error").getString("message"));
            }
            try(Client g=new Client(s)){
                trustedHello(g,HANDLE,pin,pub(ephemeral));
                JSONObject q=g.take("trusted-challenge").getJSONObject("challenge");
                g.send(j("t","trusted-auth","signature",sign(stable,q)));
                JSONObject pending=g.take("pending"),req=h.take("request");
                assertTrue(pending.getBoolean("trusted"));assertEquals(hid,pending.getString("hostId"));
                assertTrue(req.getBoolean("trusted"));assertEquals(HANDLE,req.getString("handle"));assertEquals(pub(stable),req.getString("devicePub"));
                // A trusted route still requires the ordinary short-key proof
                // exchange and host approval after client-side identity checks.
                String gid=pending.getString("id");h.send(j("t","approve","to",gid));
                h.send(msg("short-key",gid,j("pub",pub(key()))));g.take("short-key");
                g.send(msg("short-key",hid,j("ready","opaque-encrypted-ready")));h.take("short-key");
                h.send(j("t","approve","to",gid));g.take("welcome");
                h.send(j("t","kick","to",gid));g.take("ended");
            }
            // The room PIN remains usable until the host explicitly rotates it.
            try(Client again=new Client(s)){
                trustedHello(again,HANDLE,pin,pub(ephemeral));JSONObject q=again.take("trusted-challenge").getJSONObject("challenge");
                again.send(j("t","trusted-auth","signature",sign(stable,q)));String id=again.take("pending").getString("id");h.take("request");
                h.send(j("t","deny","to",id));again.take("ended");
            }
            h.send(j("t","trusted-pin-rotate"));String fresh=h.take("trusted-pin").getString("pin");assertNotEquals(pin,fresh);
            try(Client oldPin=new Client(s)){
                trustedHello(oldPin,HANDLE,pin,pub(ephemeral));JSONObject q=oldPin.take("trusted-challenge").getJSONObject("challenge");
                oldPin.send(j("t","trusted-auth","signature",sign(stable,q)));
                assertEquals(genericError,oldPin.take("error").getString("message"));
            }
            // Replacing remembered routes removes forgotten hosts.
            Thread.sleep(250);h.send(msg("trusted-register",null,j("pairs",new JSONArray())));
            assertEquals(fresh,h.take("trusted-pin").getString("pin"));
            try(Client forgotten=new Client(s)){
                trustedHello(forgotten,HANDLE,fresh,pub(ephemeral));
                JSONObject q=forgotten.take("trusted-challenge").getJSONObject("challenge");
                forgotten.send(j("t","trusted-auth","signature",sign(stable,q)));
                assertEquals(genericError,forgotten.take("error").getString("message"));
            }
        }
    }

    @Test public void shortPinAndPendingTrustAreCompatible()throws Exception{
        KeyPair stable=key(),ephemeral=key();
        try(LocalRoomServer s=server();Client h=new Client(s);Client g=new Client(s)){
            String hid=host(h);JSONObject code=quickCode(h);
            g.send(j("t","join-short","v",4,"code",code.getString("code"),"pin",code.getString("pin"),"pub",pub(ephemeral),"devicePub",pub(stable),"name","guest"));
            JSONObject pending=g.take("pending");String gid=pending.getString("id");
            assertTrue(pending.getBoolean("short"));assertEquals(ROOM,pending.getString("room"));
            assertEquals(pub(stable),h.take("request").getString("devicePub"));
            JSONObject challenge=j("room",ROOM,"host",hid,"guest",gid,"nonce",Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[16]),"pair",pub(ephemeral));
            h.send(msg("trust-challenge",gid,challenge));JSONObject delivered=g.take("trust-challenge").getJSONObject("payload");
            g.send(msg("trust-proof",hid,j("challenge",delivered,"signature",sign(stable,delivered))));
            assertEquals(gid,h.take("trust-proof").getString("from"));
            h.send(msg("short-key",gid,j("pub",pub(key()))));g.take("short-key");
            g.send(msg("short-key",hid,j("ready","wrapped")));h.take("short-key");
            h.send(j("t","approve","to",gid));g.take("welcome");
        }
    }
}
