package io.dropbridge.app;

import android.app.Activity;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import org.json.JSONObject;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;
import java.util.function.Consumer;

/** Explicit, bounded same-subnet UDP scan. Never sends credentials, clipboard,
 * persistent identity or the room secret. Human SAS verification authenticates
 * the eventual connection; discovered names are unverified display labels. */
public final class NearbyDiscovery {
    public static final int PORT=8767, MAX_PACKET=512;
    private static final SecureRandom RANDOM=new SecureRandom();
    public static final class Device {
        public final String name,address,ticket;
        Device(String name,String address,String ticket){this.name=name;this.address=address;this.ticket=ticket;}
        public String baseUrl(){return "http://"+address+":"+LocalRoomServer.PORT;}
    }
    private NearbyDiscovery(){}
    static String token(int bytes){
        byte[] b=new byte[bytes];RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }
    static boolean nonce(String n){return n!=null&&n.matches("[A-Za-z0-9_-]{22}");}
    static boolean ticket(String t){return t!=null&&t.matches("[A-Za-z0-9_-]{43}");}
    static JSONObject parse(byte[] raw,int offset,int length){
        if(length<=0||length>MAX_PACKET)return null;
        try{return new JSONObject(new String(raw,offset,length,StandardCharsets.UTF_8));}
        catch(Exception e){return null;}
    }
    static String string(JSONObject o,String key){Object v=o.opt(key);return v instanceof String?(String)v:null;}
    static boolean keys(JSONObject o,String... allowed){
        Set<String> actual=new HashSet<>();Iterator<String> it=o.keys();
        while(it.hasNext())actual.add(it.next());
        return actual.equals(new HashSet<>(Arrays.asList(allowed)));
    }
    static boolean version(JSONObject o){
        Object v=o.opt("v");return v instanceof Number&&((Number)v).doubleValue()==1.0;
    }
    static JSONObject message(Object... pairs){
        JSONObject o=new JSONObject();
        try{for(int i=0;i<pairs.length;i+=2)o.put((String)pairs[i],pairs[i+1]);}
        catch(Exception e){throw new IllegalStateException(e);}
        return o;
    }
    static byte[] wire(JSONObject o){return o.toString().getBytes(StandardCharsets.UTF_8);}
    static String cleanName(String value){
        if(value==null)return "Device";
        StringBuilder s=new StringBuilder();
        for(int i=0;i<value.length()&&s.length()<32;){int cp=value.codePointAt(i);i+=Character.charCount(cp);
            if(!Character.isISOControl(cp)&&!(cp>=0xD800&&cp<=0xDFFF)&&s.length()+Character.charCount(cp)<=32)s.appendCodePoint(cp);}
        String n=s.toString().trim();return n.isEmpty()?"Device":n;
    }
    static boolean sameSubnet(InetAddress own,InetAddress remote,int prefix){
        if(!(own instanceof Inet4Address)||!(remote instanceof Inet4Address)||prefix<8||prefix>30||
                !LocalRoomServer.isPrivateIpv4(remote.getHostAddress())||own.equals(remote))return false;
        byte[] a=own.getAddress(),b=remote.getAddress();boolean network=true,broadcast=true;
        for(int i=0;i<32;i++){int m=128>>>(i%8);
            if(i<prefix){if(((a[i/8]^b[i/8])&m)!=0)return false;}
            else{if((b[i/8]&m)!=0)network=false;else broadcast=false;}
        }
        return !network&&!broadcast;
    }
    private static final class Probe implements AutoCloseable{
        final DatagramSocket socket;final InetAddress own;final int prefix;final String nonce;
        Probe(InterfaceAddress a)throws Exception{
            own=a.getAddress();prefix=a.getNetworkPrefixLength();nonce=token(16);
            socket=new DatagramSocket(null);
            try{
                socket.setBroadcast(true);socket.bind(new InetSocketAddress(own,0));
                socket.setSoTimeout(35);
                byte[] payload=wire(message("v",1,"t","query","nonce",nonce));
                socket.send(new DatagramPacket(payload,payload.length,a.getBroadcast(),PORT));
            }catch(Exception e){socket.close();throw e;}
        }
        @Override public void close(){socket.close();}
    }
    /** Call from an explicit user gesture; callbacks always return to UI. */
    public static void scan(Activity activity,Consumer<List<Device>> result,Consumer<String> error){
        Thread thread=new Thread(()->{
            List<Probe> probes=new ArrayList<>();
            Map<String,Device> found=new LinkedHashMap<>();
            Set<InetAddress> local=new HashSet<>();
            try{
                Set<String> allowedInterfaces=new HashSet<>();
                ConnectivityManager cm=(ConnectivityManager)activity.getApplicationContext().getSystemService(Activity.CONNECTIVITY_SERVICE);
                if(cm!=null)try{
                    for(Network n:cm.getAllNetworks()){
                        NetworkCapabilities c=cm.getNetworkCapabilities(n);LinkProperties p=cm.getLinkProperties(n);
                        if(c!=null&&p!=null&&!c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)&&
                            (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)||c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)))
                            allowedInterfaces.add(p.getInterfaceName());
                    }
                }catch(Exception ignored){}
                Enumeration<NetworkInterface> interfaces=NetworkInterface.getNetworkInterfaces();
                while(interfaces!=null&&interfaces.hasMoreElements()){
                    NetworkInterface ni=interfaces.nextElement();
                    if(!ni.isUp()||ni.isLoopback()||ni.isVirtual())continue;
                    String n=ni.getName().toLowerCase(Locale.ROOT);
                    if(!allowedInterfaces.contains(ni.getName())&&!n.matches("(wlan|swlan|ap|softap|wifi|eth|usb|rndis).*"))continue;
                    for(InterfaceAddress a:ni.getInterfaceAddresses()){
                        if(!(a.getAddress() instanceof Inet4Address)||!LocalRoomServer.isPrivateIpv4(a.getAddress().getHostAddress())||a.getBroadcast()==null||a.getNetworkPrefixLength()<8||a.getNetworkPrefixLength()>30)continue;
                        local.add(a.getAddress());
                        if(probes.size()<6)try{probes.add(new Probe(a));}catch(Exception ignored){}
                    }
                }
                if(probes.isEmpty())throw new IllegalStateException("Join a private Wi-Fi network first.");
                long end=System.nanoTime()+2_200_000_000L;
                while(System.nanoTime()<end&&found.size()<32){
                    for(Probe p:probes){
                        byte[] raw=new byte[MAX_PACKET+1];DatagramPacket packet=new DatagramPacket(raw,raw.length);
                        try{p.socket.receive(packet);}catch(SocketTimeoutException e){continue;}
                        InetAddress ip=packet.getAddress();
                        if(local.contains(ip)||!sameSubnet(p.own,ip,p.prefix))continue;
                        JSONObject o=parse(raw,packet.getOffset(),packet.getLength());
                        if(o==null||!keys(o,"v","t","nonce","name","ticket")||!version(o)||
                            !"offer".equals(string(o,"t"))||!p.nonce.equals(string(o,"nonce"))||!ticket(string(o,"ticket")))continue;
                        found.put(ip.getHostAddress(),new Device(cleanName(string(o,"name")),ip.getHostAddress(),string(o,"ticket")));
                        if(found.size()>=32)break;
                    }
                }
                List<Device> list=new ArrayList<>(found.values());
                list.sort(Comparator.comparing(d->d.name.toLowerCase(Locale.ROOT)));
                activity.runOnUiThread(()->result.accept(list));
            }catch(Exception e){activity.runOnUiThread(()->error.accept("Nearby devices unavailable. Check Wi-Fi or use an invitation."));}
            finally{for(Probe p:probes)p.close();}
        },"DropBridge scan nearby");
        thread.setDaemon(true);thread.start();
    }
}
