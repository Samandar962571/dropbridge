package io.dropbridge.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.*;

/**
 * Explicit offline nearby mode. The OS owns Wi-Fi activation and permission
 * prompts; no private Wi-Fi passwords are persisted. Only a private interface
 * chosen by the user (or clearly identified as the just-created hotspot) is
 * used for LocalRoomServer.
 */
public final class OfflineNetwork {
    public interface Listener {
        void onOfflineStatus(String message);
        void onOfflineReady(String baseUrl, String ssid, String password);
        void onOfflineError(String message);
    }
    private static final int REQUEST_HOTSPOT = 0x4432;
    private java.lang.ref.WeakReference<Activity> activity = new java.lang.ref.WeakReference<>(null);
    private final Context app;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final WifiManager wifi;
    private final ConnectivityManager connectivity;
    private WifiManager.LocalOnlyHotspotReservation hotspot;
    private LocalRoomServer server;
    private int generation;
    private boolean afterPermission;
    private String pendingSsid,pendingPassword;
    private ConnectivityManager.NetworkCallback joinedWifi;
    private String activeAddress;

    public OfflineNetwork(Context context, Listener listener) {
        this.listener=listener;
        app=context.getApplicationContext();
        wifi=(WifiManager)app.getSystemService(Context.WIFI_SERVICE);
        connectivity=(ConnectivityManager)app.getSystemService(Context.CONNECTIVITY_SERVICE);
    }
    void attach(Activity value) { activity=new java.lang.ref.WeakReference<>(value); }
    void detach(Activity value) { if(activity.get()==value)activity.clear(); }
    private boolean requestNearbyPermissions() {
        Activity current=activity.get();
        if(current==null||current.isFinishing()||current.isDestroyed())return false;
        current.requestPermissions(neededPermissions(),REQUEST_HOTSPOT);return true;
    }
    /**
     * Addresses on current Wi-Fi, wired/USB LAN or a device hotspot.
     * Cellular/P2P/VPN interfaces are not offered as shareable room hosts.
     */
    public List<String> availableAddresses() {
        return new ArrayList<>(addresses().keySet());
    }
    private Map<String,String> addresses(){
        LinkedHashMap<String,String> found=new LinkedHashMap<>();
        // Android's ConnectivityManager reports the current validated and
        // unvalidated Wi-Fi/Ethernet networks. Use both, not only the default
        // internet route (which can be cellular on a local-only hotspot).
        if(connectivity!=null)try {
            for(Network n:connectivity.getAllNetworks()){
                NetworkCapabilities caps=connectivity.getNetworkCapabilities(n);
                if(caps==null||caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)||
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)&&!caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))continue;
                LinkProperties lp=connectivity.getLinkProperties(n);if(lp==null)continue;
                for(LinkAddress la:lp.getLinkAddresses()){
                    String ip=la.getAddress().getHostAddress();
                    if(la.getAddress() instanceof Inet4Address&&LocalRoomServer.isPrivateIpv4(ip))found.put(ip,lp.getInterfaceName());
                }
            }
        }catch(Exception ignored){}
        // Soft AP interfaces can be absent from the network list.
        try {
            Enumeration<NetworkInterface> interfaces=NetworkInterface.getNetworkInterfaces();
            if(interfaces!=null)while(interfaces.hasMoreElements()){
                NetworkInterface ni=interfaces.nextElement();
                String name=ni.getName().toLowerCase(Locale.ROOT);
                if(!ni.isUp()||ni.isLoopback()||ni.isVirtual())continue;
                if(!name.startsWith("wlan")&&!name.startsWith("swlan")&&!name.startsWith("ap")&&!name.startsWith("softap")&&
                        !name.startsWith("wifi")&&!name.startsWith("eth")&&!name.startsWith("usb")&&!name.startsWith("rndis"))continue;
                // Wi-Fi Direct management interfaces aren't the chosen hotspot.
                if(name.startsWith("p2p"))continue;
                Enumeration<InetAddress> addrs=ni.getInetAddresses();
                while(addrs.hasMoreElements()){
                    InetAddress a=addrs.nextElement();String ip=a.getHostAddress();
                    if(a instanceof Inet4Address&&LocalRoomServer.isPrivateIpv4(ip))found.putIfAbsent(ip,name);
                }
            }
        }catch(Exception ignored){}
        return found;
    }
    private void status(String text){listener.onOfflineStatus(text);}
    private void error(String text){listener.onOfflineError(text);}
    private String neededPermission(){
        return Build.VERSION.SDK_INT>=33?Manifest.permission.NEARBY_WIFI_DEVICES:Manifest.permission.ACCESS_FINE_LOCATION;
    }
    private String[] neededPermissions(){
        return Build.VERSION.SDK_INT>=33
                ?new String[]{Manifest.permission.NEARBY_WIFI_DEVICES}
                :new String[]{Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION};
    }
    public void startHotspot(){
        stop();
        if(wifi==null){error("Wi-Fi hotspot is unavailable on this device.");return;}
        String permission=neededPermission();
        if(app.checkSelfPermission(permission)!=PackageManager.PERMISSION_GRANTED){
            afterPermission=true;if(!requestNearbyPermissions()){afterPermission=false;error("Open DropBridge to grant Nearby Wi-Fi permission.");}
            return;
        }
        beginHotspot();
    }
    public boolean onRequestPermissionsResult(int requestCode,String[] permissions,int[] grantResults){
        if(requestCode!=REQUEST_HOTSPOT)return false;
        boolean pending=afterPermission;afterPermission=false;
        String ssid=pendingSsid,password=pendingPassword;pendingSsid=null;pendingPassword=null;
        if(!pending)return true;
        if(app.checkSelfPermission(neededPermission())==PackageManager.PERMISSION_GRANTED){
            if(ssid==null)beginHotspot();else beginJoin(ssid,password);
        }else error("Nearby Wi-Fi permission is needed. You can still connect through Wi-Fi settings.");
        return true;
    }
    private void beginHotspot(){
        int epoch=++generation;
        Map<String,String> before=addresses();
        status("Starting a private, local-only hotspot…");
        try {
            wifi.startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback(){
                @Override public void onStarted(WifiManager.LocalOnlyHotspotReservation reservation){
                    if(epoch!=generation){reservation.close();return;}
                    hotspot=reservation;
                    String ssid,password;
                    try {
                        if(Build.VERSION.SDK_INT>=30) {
                            SoftApConfiguration config=reservation.getSoftApConfiguration();
                            ssid=config.getSsid();password=config.getPassphrase();
                        }else{
                            WifiConfiguration config=reservation.getWifiConfiguration();
                            ssid=unquote(config.SSID);password=unquote(config.preSharedKey);
                        }
                    }catch(Exception e){stop();error("Could not read hotspot credentials. Set up a normal hotspot in Wi-Fi settings instead.");return;}
                    // Modern Android creates a protected SSID and passphrase.
                    // Don't expose/host on an unexpected open AP.
                    if(ssid==null||ssid.isEmpty()||password==null||password.isEmpty()){
                        stop();error("Protected hotspot credentials unavailable. Use a password-protected Wi-Fi network.");return;
                    }
                    status("Hotspot created. Detecting its local address…");
                    detectHotspot(epoch,before,ssid,password,24);
                }
                @Override public void onStopped(){
                    if(epoch!=generation)return;
                    stop();error("Nearby hotspot stopped by Android. Reconnect on Wi-Fi or start again.");
                }
                @Override public void onFailed(int reason){
                    if(epoch!=generation)return;
                    stop();
                    String detail;
                    switch(reason){
                        case WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL: detail="No Wi-Fi channel available.";break;
                        case WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE: detail="Current Wi-Fi/tethering mode conflicts with a local-only hotspot.";break;
                        case WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED: detail="Device policy does not allow starting a hotspot.";break;
                        default: detail="Android could not create a local-only hotspot.";break;
                    }
                    error(detail+" Use your usual Wi-Fi or a password-protected hotspot and choose Host on LAN.");
                }
            },main);
        }catch(SecurityException e){stop();error("Android did not grant hotspot access. Enable required Wi-Fi permission (and Location on Android 8–12), then retry.");}
        catch(RuntimeException e){stop();error("Unable to start hotspot. Use an existing private Wi-Fi network.");}
    }
    private static String unquote(String value){
        if(value!=null&&value.length()>=2&&value.startsWith("\"")&&value.endsWith("\""))return value.substring(1,value.length()-1);
        return value;
    }
    private void detectHotspot(int epoch,Map<String,String> before,String ssid,String password,int remaining){
        if(epoch!=generation||hotspot==null)return;
        Map<String,String> after=addresses();
        List<String> added=new ArrayList<>(),ap=new ArrayList<>();
        for(Map.Entry<String,String> e:after.entrySet()){
            String name=e.getValue()==null?"":e.getValue().toLowerCase(Locale.ROOT);
            boolean isAp=name.startsWith("ap")||name.startsWith("softap")||name.startsWith("swlan");
            if(!before.containsKey(e.getKey())&&(isAp||name.startsWith("wlan")||name.startsWith("wifi")))added.add(e.getKey());
            if(isAp&&!before.containsKey(e.getKey()))ap.add(e.getKey());
        }
        String choice=ap.size()==1?ap.get(0):ap.isEmpty()&&added.size()==1?added.get(0):null;
        if(choice!=null){startServer(epoch,choice,ssid,password);return;}
        if(remaining>0){main.postDelayed(()->detectHotspot(epoch,before,ssid,password,remaining-1),400);return;}
        // Some Android vendors hide the AP interface/IP. Don't accidentally
        // host on the original Wi-Fi network or assume a historic 192.168.43.1.
        stop();error("Android did not expose an identifiable hotspot interface. Start a hotspot in Settings, then select the LAN address.");
    }
    public void hostOnLan(String ipv4){
        stop();int epoch=++generation;
        if(!LocalRoomServer.isPrivateIpv4(ipv4)||!availableAddresses().contains(ipv4)){
            error("Select an active private Wi-Fi/Ethernet address.");return;
        }
        startServer(epoch,ipv4,"","");
    }
    private void startServer(int epoch,String ipv4,String ssid,String password){
        status("Opening a private room on "+ipv4+"…");
        // DNS/interface calls and socket bind don't block the UI. Epoch guards
        // against cancellation or selecting another network while binding.
        Thread worker=new Thread(()->{
            LocalRoomServer local=null;
            try {
                local=new LocalRoomServer(ipv4);
                LocalRoomServer ready=local;
                main.post(()->{
                    if(epoch!=generation){ready.close();return;}
                    server=ready;activeAddress=ipv4;
                    listener.onOfflineReady(ready.baseUrl(),ssid,password);
                    checkInterface(epoch);
                });
            }catch(Exception e){
                if(local!=null)local.close();
                main.post(()->{if(epoch==generation){stop();error("Could not open nearby room on this address. Check Wi-Fi and whether port 8766 is in use.");}});
            }
        },"DropBridge nearby startup");
        worker.setDaemon(true);worker.start();
    }
    // Hotspot/adapter disappearance closes room rather than silently switching
    // to another interface or continuing stale routing.
    private void checkInterface(int epoch){
        main.postDelayed(()->{
            if(epoch!=generation||server==null)return;
            if(activeAddress==null||!availableAddresses().contains(activeAddress)){
                stop();error("Nearby Wi-Fi address changed. Open a new local room.");
            }else checkInterface(epoch);
        },5000);
    }
    /** Visible only while an explicitly opened local host room is active. */
    public boolean setNearbyVisible(boolean visible){
        return server!=null&&server.setNearbyVisible(visible);
    }
    /**
     * Optional user-approved join for a WPA2 local-only hotspot. Android's
     * system network picker owns confirmation; no silent Wi-Fi modification.
     * The request keeps this no-internet network available while the room is
     * active, but doesn't bind the whole process or redirect internet traffic.
     */
    public void joinHotspot(String ssid,String password){
        stop();
        if(Build.VERSION.SDK_INT<29){
            status("Connect to this hotspot using Android Wi-Fi settings, then scan the room invitation.");
            openWifiSettings();return;
        }
        if(ssid==null||ssid.isEmpty()||ssid.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>32||password==null||password.length()<8||password.length()>63){
            error("Check the hotspot name and its 8–63 character password.");return;
        }
        if(app.checkSelfPermission(neededPermission())!=PackageManager.PERMISSION_GRANTED){
            afterPermission=true;pendingSsid=ssid;pendingPassword=password;
            if(!requestNearbyPermissions()){afterPermission=false;error("Open DropBridge to grant Nearby Wi-Fi permission.");}return;
        }
        beginJoin(ssid,password);
    }
    private void beginJoin(String ssid,String password){
        if(Build.VERSION.SDK_INT<29||connectivity==null){
            status("Connect to the hotspot in Wi-Fi settings, then scan its room invitation.");openWifiSettings();return;
        }
        int epoch=++generation;
        try{
            WifiNetworkSpecifier specifier=new WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(password).build();
            NetworkRequest request=new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(specifier).build();
            ConnectivityManager.NetworkCallback callback=new ConnectivityManager.NetworkCallback(){
                @Override public void onAvailable(Network network){
                    main.post(()->{if(epoch==generation&&joinedWifi==this)status("Nearby Wi-Fi connected. Scan the host’s DropBridge room QR.");});
                }
                @Override public void onUnavailable(){
                    main.post(()->{if(epoch==generation&&joinedWifi==this){stop();error("Android could not join the requested hotspot. Check the passphrase, or connect through Wi-Fi settings.");}});
                }
                @Override public void onLost(Network network){
                    main.post(()->{if(epoch==generation&&joinedWifi==this)status("Nearby Wi-Fi connection was lost. Reconnect to the host’s network.");});
                }
            };
            joinedWifi=callback;
            status("Approve the nearby Wi-Fi connection in Android’s system dialog.");
            connectivity.requestNetwork(request,callback,45000);
        }catch(RuntimeException e){
            stop();error("Android could not request this nearby Wi-Fi network. Connect through Wi-Fi settings instead.");
        }
    }
    public void openWifiSettings(){
        try {Activity current=activity.get();if(current==null)throw new IllegalStateException();current.startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));}
        catch(Exception e){error("Open Wi-Fi settings manually and connect to the host's network.");}
    }
    public void stop(){
        generation++;afterPermission=false;pendingSsid=null;pendingPassword=null;activeAddress=null;
        ConnectivityManager.NetworkCallback callback=joinedWifi;joinedWifi=null;
        if(callback!=null&&connectivity!=null)try{connectivity.unregisterNetworkCallback(callback);}catch(RuntimeException ignored){}
        LocalRoomServer old=server;server=null;
        if(old!=null)old.close();
        WifiManager.LocalOnlyHotspotReservation ap=hotspot;hotspot=null;
        if(ap!=null)try{ap.close();}catch(Exception ignored){}
    }
}
