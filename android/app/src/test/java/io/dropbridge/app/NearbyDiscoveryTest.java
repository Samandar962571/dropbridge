package io.dropbridge.app;

import org.json.JSONObject;
import org.junit.Test;
import java.net.InetAddress;
import java.util.HashSet;
import java.util.Set;
import static org.junit.Assert.*;

public class NearbyDiscoveryTest {
    @Test public void sourceSubnetRestrictsBroadcastToLocalPrivateAddresses()throws Exception{
        InetAddress host=InetAddress.getByName("192.168.3.8");
        assertTrue(NearbyDiscovery.sameSubnet(host,InetAddress.getByName("192.168.3.9"),24));
        assertFalse(NearbyDiscovery.sameSubnet(host,host,24));
        assertFalse(NearbyDiscovery.sameSubnet(host,InetAddress.getByName("192.168.4.9"),24));
        assertFalse(NearbyDiscovery.sameSubnet(host,InetAddress.getByName("192.168.3.0"),24));
        assertFalse(NearbyDiscovery.sameSubnet(host,InetAddress.getByName("192.168.3.255"),24));
        assertFalse(NearbyDiscovery.sameSubnet(host,InetAddress.getByName("8.8.8.8"),24));
        assertFalse(NearbyDiscovery.sameSubnet(host,InetAddress.getByName("127.0.0.1"),8));
        assertFalse(NearbyDiscovery.sameSubnet(host,InetAddress.getByName("192.168.3.9"),0));
        assertFalse(NearbyDiscovery.sameSubnet(host,InetAddress.getByName("192.168.3.9"),32));
        assertFalse(NearbyDiscovery.sameSubnet(host,InetAddress.getByName("::1"),24));
        // Non-octet prefix.
        assertTrue(NearbyDiscovery.sameSubnet(InetAddress.getByName("10.0.4.2"),InetAddress.getByName("10.0.7.3"),22));
        assertFalse(NearbyDiscovery.sameSubnet(InetAddress.getByName("10.0.4.2"),InetAddress.getByName("10.0.8.1"),22));
    }
    @Test public void randomNonceAndTicketFormatAndBoundedParsing(){
        Set<String> seen=new HashSet<>();
        for(int i=0;i<64;i++){
            String n=NearbyDiscovery.token(16),t=NearbyDiscovery.token(32);
            assertTrue(NearbyDiscovery.nonce(n));assertTrue(NearbyDiscovery.ticket(t));
            assertTrue(seen.add(n));assertTrue(seen.add(t));
        }
        assertFalse(NearbyDiscovery.ticket("expired"));
        assertFalse(NearbyDiscovery.nonce("1234"));
        assertNull(NearbyDiscovery.parse(new byte[513],0,513));
        assertNull(NearbyDiscovery.parse(new byte[0],0,0));
        JSONObject query=NearbyDiscovery.message("v",1,"t","query","nonce",NearbyDiscovery.token(16));
        byte[] raw=NearbyDiscovery.wire(query);
        JSONObject decoded=NearbyDiscovery.parse(raw,0,raw.length);
        assertNotNull(decoded);assertTrue(NearbyDiscovery.version(decoded));assertTrue(NearbyDiscovery.keys(decoded,"v","t","nonce"));
        assertFalse(NearbyDiscovery.keys(decoded,"v","t","nonce","ticket"));
        assertFalse(NearbyDiscovery.version(NearbyDiscovery.message("v","1")));
        assertFalse(NearbyDiscovery.version(NearbyDiscovery.message("v",1.5)));
        assertEquals("Device",NearbyDiscovery.cleanName("\n\t"));
        assertEquals("Laptop",NearbyDiscovery.cleanName(" Lap\ntop "));
    }
}
