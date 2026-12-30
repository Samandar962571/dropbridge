package io.dropbridge.app;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.ECPublicKey;
import java.security.spec.*;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.*;
import javax.crypto.spec.*;

final class RoomCrypto {
    static final int CHUNK=48*1024;
    static final SecureRandom RNG=new SecureRandom();
    static byte[] utf(String s){return s.getBytes(StandardCharsets.UTF_8);}
    static byte[] random(int n){byte[] b=new byte[n];RNG.nextBytes(b);return b;}
    static String id(){return b64(random(16));}
    static String b64(byte[] b){return Base64.getUrlEncoder().withoutPadding().encodeToString(b);}
    static byte[] decode(String s) throws GeneralSecurityException {
        if(s==null || !s.matches("[A-Za-z0-9_-]*"))throw new GeneralSecurityException("Invalid encoding");
        try{byte[] b=Base64.getUrlDecoder().decode(s);if(!b64(b).equals(s))throw new GeneralSecurityException("Invalid encoding");return b;}
        catch(IllegalArgumentException e){throw new GeneralSecurityException("Invalid encoding");}
    }
    static String hex(byte[] b){StringBuilder s=new StringBuilder(b.length*2);for(byte x:b)s.append(Character.forDigit((x>>>4)&15,16)).append(Character.forDigit(x&15,16));return s.toString();}
    static byte[] digest(byte[] b) throws GeneralSecurityException {return MessageDigest.getInstance("SHA-256").digest(b);}
    static String room(String secret) throws GeneralSecurityException {byte[] b=decode(secret);if(b.length!=16)throw new GeneralSecurityException("Invalid invitation");return hex(digest(b));}
    static byte[] mac(byte[] key,byte[] msg) throws GeneralSecurityException {
        Mac m=Mac.getInstance("HmacSHA256");m.init(new SecretKeySpec(key,"HmacSHA256"));return m.doFinal(msg);
    }
    static byte[] concat(byte[]... arrays){int n=0;for(byte[] b:arrays)n+=b.length;ByteBuffer out=ByteBuffer.allocate(n);for(byte[] b:arrays)out.put(b);return out.array();}
    static byte[] hkdf(byte[] shared,byte[] salt,byte[] info,int len) throws GeneralSecurityException {
        byte[] prk=mac(salt,shared),t=new byte[0],result=new byte[len];int off=0;
        for(int i=1;off<len;i++){t=mac(prk,concat(t,info,new byte[]{(byte)i}));int n=Math.min(t.length,len-off);System.arraycopy(t,0,result,off,n);off+=n;}
        return result;
    }
    static KeyPair ephemeral() throws GeneralSecurityException {
        KeyPairGenerator gen=KeyPairGenerator.getInstance("EC");gen.initialize(new ECGenParameterSpec("secp256r1"));return gen.generateKeyPair();
    }
    static byte[] fixed(BigInteger v) throws GeneralSecurityException {
        byte[] x=v.toByteArray();if(x.length>33||(x.length==33&&x[0]!=0))throw new GeneralSecurityException("Invalid integer");
        byte[] out=new byte[32];int n=Math.min(32,x.length);System.arraycopy(x,x.length-n,out,32-n,n);return out;
    }
    static String pub(PublicKey p) throws GeneralSecurityException {
        if(!(p instanceof ECPublicKey))throw new GeneralSecurityException("Invalid EC key");
        ECPoint point=((ECPublicKey)p).getW();
        return b64(concat(new byte[]{4},fixed(point.getAffineX()),fixed(point.getAffineY())));
    }
    static PublicKey key(String s) throws GeneralSecurityException{
        byte[] raw=decode(s);if(raw.length!=65||raw[0]!=4)throw new GeneralSecurityException("Invalid public key");
        AlgorithmParameters p=AlgorithmParameters.getInstance("EC");p.init(new ECGenParameterSpec("secp256r1"));
        ECParameterSpec spec=p.getParameterSpec(ECParameterSpec.class);
        BigInteger x=new BigInteger(1,Arrays.copyOfRange(raw,1,33)),y=new BigInteger(1,Arrays.copyOfRange(raw,33,65));
        // Explicitly reject off-curve coordinates, even on permissive providers.
        BigInteger prime=((ECFieldFp)spec.getCurve().getField()).getP();
        if(x.compareTo(prime)>=0||y.compareTo(prime)>=0||!y.multiply(y).mod(prime).equals(x.multiply(x).multiply(x).add(spec.getCurve().getA().multiply(x)).add(spec.getCurve().getB()).mod(prime)))throw new GeneralSecurityException("Invalid EC point");
        return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x,y),spec));
    }
    static String fingerprint(String pub) throws GeneralSecurityException {key(pub);return hex(digest(decode(pub)));}
    static byte[] shared(KeyPair local,String remote) throws GeneralSecurityException {
        KeyAgreement ka=KeyAgreement.getInstance("ECDH");ka.init(local.getPrivate());ka.doPhase(key(remote),true);return ka.generateSecret();
    }
    static String proof(String secret,String room,String id,String pub) throws GeneralSecurityException{return b64(mac(decode(secret),utf("DropBridge/key/v1|"+room+"|"+id+"|"+pub)));}
    static byte[] peerKey(KeyPair local,String secret,String room,String me,String remoteId,String remotePub,String tag) throws GeneralSecurityException {
        if(!MessageDigest.isEqual(decode(tag),decode(proof(secret,room,remoteId,remotePub))))throw new GeneralSecurityException("Peer verification failed");
        String pair=me.compareTo(remoteId)<0?me+"|"+remoteId:remoteId+"|"+me;
        return hkdf(shared(local,remotePub),digest(decode(secret)),utf("DropBridge/pair/v1|"+room+"|"+pair),32);
    }
    static final class ShortKey {final byte[] key;final String sas;ShortKey(byte[] k,String s){key=k;sas=s;}}
    static ShortKey shortKey(KeyPair local,String remote,String room,String host,String guest,String hostPub,String guestPub) throws GeneralSecurityException{
        byte[] secret=shared(local,remote), salt=digest(utf("DropBridge/short/v1|"+room+"|"+host+"|"+guest+"|"+hostPub+"|"+guestPub));
        byte[] check=hkdf(secret,salt,utf("human verification"),4);
        long val=ByteBuffer.wrap(check).getInt()&0xffffffffL;
        return new ShortKey(hkdf(secret,salt,utf("invite encryption"),32),String.format(java.util.Locale.US,"%06d",val%1000000L));
    }
    static byte[] cipher(boolean encrypt,byte[] key,byte[] iv,byte[] aad,byte[] data) throws GeneralSecurityException{
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(encrypt?Cipher.ENCRYPT_MODE:Cipher.DECRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,iv));cipher.updateAAD(aad);return cipher.doFinal(data);
    }
    static byte[] aad(String room,String from,String to){return utf("DropBridge/data/v1|"+room+"|"+from+"|"+to);}
    static String pack(byte[] key,String room,String from,String to,String json) throws GeneralSecurityException {
        byte[] iv=random(12);return b64(concat(iv,cipher(true,key,iv,aad(room,from,to),utf(json))));
    }
    static String unpack(byte[] key,String room,String from,String to,String packet) throws Exception{
        byte[] b=decode(packet);if(b.length<29||b.length>95000)throw new GeneralSecurityException("Invalid frame");
        return new String(cipher(false,key,Arrays.copyOfRange(b,0,12),aad(room,from,to),Arrays.copyOfRange(b,12,b.length)),StandardCharsets.UTF_8);
    }
    static byte[] chunkAad(String room,String from,String to,byte[] header){return concat(utf("DropBridge/chunk/v2|"+room+"|"+from+"|"+to+"|"),header);}
    static byte[] packChunk(byte[] key,String room,String from,String to,String id,int seq,byte[] data) throws GeneralSecurityException {
        byte[] r=decode(id);if(r.length!=16||seq<0||data.length<1||data.length>CHUNK)throw new GeneralSecurityException("Invalid chunk");
        byte[] header=ByteBuffer.allocate(21).put((byte)0xd2).put(r).putInt(seq).array(),iv=random(12);
        return concat(header,iv,cipher(true,key,iv,chunkAad(room,from,to,header),data));
    }
    static final class Chunk {final String id;final int seq;final byte[] bytes;Chunk(String id,int seq,byte[] b){this.id=id;this.seq=seq;this.bytes=b;}}
    static Chunk unpackChunk(byte[] key,String room,String from,String to,byte[] data) throws GeneralSecurityException{
        if(data.length<50||data.length>49+CHUNK||(data[0]&255)!=0xd2)throw new GeneralSecurityException("Invalid chunk");
        byte[] header=Arrays.copyOf(data,21),iv=Arrays.copyOfRange(data,21,33);
        int seq=ByteBuffer.wrap(header,17,4).getInt();if(seq<0)throw new GeneralSecurityException("Invalid sequence");
        return new Chunk(b64(Arrays.copyOfRange(header,1,17)),seq,cipher(false,key,iv,chunkAad(room,from,to,header),Arrays.copyOfRange(data,33,data.length)));
    }
    static byte[] signatureRaw(byte[] der) throws GeneralSecurityException {
        // P-256 ECDSA DER signatures have one-byte lengths.
        try{
            if(der.length<8||der[0]!=48||(der[1]&255)!=der.length-2||der[2]!=2)throw new IllegalArgumentException();
            int rn=der[3]&255,sp=4+rn;
            if(rn<1||rn>33||sp+2>=der.length||der[sp]!=2)throw new IllegalArgumentException();
            int sn=der[sp+1]&255;if(sn<1||sn>33||sp+2+sn!=der.length)throw new IllegalArgumentException();
            return concat(fixed(new BigInteger(1,Arrays.copyOfRange(der,4,sp))),fixed(new BigInteger(1,Arrays.copyOfRange(der,sp+2,der.length))));
        }catch(Exception e){throw new GeneralSecurityException("Invalid signature");}
    }
    static byte[] signatureDer(byte[] raw) throws GeneralSecurityException {
        if(raw.length!=64)throw new GeneralSecurityException("Invalid signature");
        byte[] r=new BigInteger(1,Arrays.copyOf(raw,32)).toByteArray(),s=new BigInteger(1,Arrays.copyOfRange(raw,32,64)).toByteArray();
        return concat(new byte[]{48,(byte)(4+r.length+s.length),2,(byte)r.length},r,new byte[]{2,(byte)s.length},s);
    }
    static boolean verify(String pub,byte[] msg,String sig){
        try{Signature v=Signature.getInstance("SHA256withECDSA");v.initVerify(key(pub));v.update(msg);return v.verify(signatureDer(decode(sig)));}
        catch(Exception e){return false;}
    }
}
