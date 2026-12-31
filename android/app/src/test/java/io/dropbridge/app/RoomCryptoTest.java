package io.dropbridge.app;

import static org.junit.Assert.*;
import org.junit.Test;
import org.json.JSONObject;
import java.security.KeyPair;
import java.security.Signature;
import java.util.Arrays;

/** WebCrypto-generated vectors exercise the same AES-GCM/HMAC/chunk framing
 * used by the existing web and Windows clients, not a native-only loopback. */
public class RoomCryptoTest {
    private static final String SECRET="AAECAwQFBgcICQoLDA0ODw";
    private static final String ROOM="be45cb2605bf36bebde684841a28f0fd43c69850a3dce5fedba69928ee3a8991";
    private static final String FROM="0123456789abcdef01234567",TO="89abcdef0123456789abcdef",ID="__79_Pv6-fj39vX08_Lx8A";
    private static final String WEB_PUB="BJjExOGqOE6JiUUV8xKOnMttxIBJNSJOy0rYP1uEo2hV3aLHG73PkZghFDveKCIknwVqfFRSxo7Q3uIGh0VSJTM";
    private byte[] key(){byte[] key=new byte[32];for(int i=0;i<32;i++)key[i]=(byte)i;return key;}

    @Test public void decodeActualWebCryptoControlAndBinary() throws Exception {
        assertEquals(ROOM,RoomCrypto.room(SECRET));
        assertEquals("ZK7J7Fj0v8N7OKh_6LTSnz8kUkrog6R6ib1aCg7Itn8",RoomCrypto.proof(SECRET,ROOM,FROM,WEB_PUB));
        String wire="posIERNV3ByrtmcM8W5WbBjo_9NIOlxRoX_SCCesxhM_WS8fJFgfbXEO8x0eFNAlh1Pr--d_U-yKKmHZMJW8Bvqd75Ba8m0RmyYyeW7muPy29_WRIM1rsbmxGTaqiJJoRxM";
        JSONObject m=new JSONObject(RoomCrypto.unpack(key(),ROOM,FROM,TO,wire));
        assertEquals("text",m.getString("t"));assertEquals(ID,m.getString("id"));assertEquals("native → web ₹",m.getString("text"));
        RoomCrypto.Chunk chunk=RoomCrypto.unpackChunk(key(),ROOM,FROM,TO,RoomCrypto.decode("0v_-_fz7-vn49_b19PPy8fAAAAAEK2cUZPhpoUDh7jGGKN0Ns13UjIuwIL6dDAmKiYE8N7_pyg"));
        assertEquals(ID,chunk.id);assertEquals(4,chunk.seq);assertArrayEquals(new byte[]{0,1,2,(byte)255,(byte)128,7},chunk.bytes);
    }
    @Test public void symmetricPairAndTamperRejection() throws Exception {
        KeyPair a=RoomCrypto.ephemeral(),b=RoomCrypto.ephemeral();
        String ap=RoomCrypto.pub(a.getPublic()),bp=RoomCrypto.pub(b.getPublic());
        byte[] ak=RoomCrypto.peerKey(a,SECRET,ROOM,FROM,TO,bp,RoomCrypto.proof(SECRET,ROOM,TO,bp));
        byte[] bk=RoomCrypto.peerKey(b,SECRET,ROOM,TO,FROM,ap,RoomCrypto.proof(SECRET,ROOM,FROM,ap));
        assertArrayEquals(ak,bk);
        RoomCrypto.ShortKey sa=RoomCrypto.shortKey(a,bp,ROOM,FROM,TO,ap,bp),sb=RoomCrypto.shortKey(b,ap,ROOM,FROM,TO,ap,bp);
        assertArrayEquals(sa.key,sb.key);assertEquals(sa.sas,sb.sas);assertTrue(sa.sas.matches("[0-9]{6}"));
        byte[] data=new byte[RoomCrypto.CHUNK];for(int i=0;i<data.length;i++)data[i]=(byte)(i%251);
        byte[] wire=RoomCrypto.packChunk(ak,ROOM,FROM,TO,ID,17,data);
        assertArrayEquals(data,RoomCrypto.unpackChunk(bk,ROOM,FROM,TO,wire).bytes);
        wire[17]^=1;
        try{RoomCrypto.unpackChunk(bk,ROOM,FROM,TO,wire);fail("Tampered seq");}catch(Exception expected){}
        String encrypted=RoomCrypto.pack(ak,ROOM,FROM,TO,"{}");
        try{RoomCrypto.unpack(bk,ROOM,TO,FROM,encrypted);fail("Wrong direction");}catch(Exception expected){}
        try{RoomCrypto.peerKey(a,SECRET,ROOM,FROM,TO,bp,RoomCrypto.proof(SECRET,ROOM,FROM,bp));fail("Wrong peer proof");}catch(Exception expected){}
        byte[] invalid=new byte[65];invalid[0]=4;try{RoomCrypto.key(RoomCrypto.b64(invalid));fail("Off-curve point");}catch(Exception expected){}
    }
    @Test public void deviceChallengeUsesWebSignatureFormat() throws Exception {
        KeyPair identity=RoomCrypto.ephemeral();String pub=RoomCrypto.pub(identity.getPublic());
        JSONObject challenge=new JSONObject().put("room",ROOM).put("guest",TO).put("host",FROM).put("nonce",ID).put("pair",WEB_PUB);
        byte[] expected=RoomCrypto.utf("DropBridge/device/v1|"+ROOM+"|"+TO+"|"+FROM+"|"+ID+"|short|"+WEB_PUB);
        assertArrayEquals(expected,NativeIdentity.challengeBytes(challenge));
        Signature nativeSig=Signature.getInstance("SHA256withECDSA");nativeSig.initSign(identity.getPrivate());nativeSig.update(expected);
        String raw=RoomCrypto.b64(RoomCrypto.signatureRaw(nativeSig.sign()));assertEquals(86,raw.length());
        assertTrue(NativeIdentity.verify(pub,challenge,raw));
        challenge.put("nonce",RoomCrypto.id());assertFalse(NativeIdentity.verify(pub,challenge,raw));
    }
}
