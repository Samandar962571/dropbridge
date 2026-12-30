package io.dropbridge.app;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.security.*;
import java.security.spec.ECGenParameterSpec;
import org.json.JSONObject;

final class NativeIdentity {
    private static final String ALIAS="DropBridge-device-v1";
    final String pub,id;
    private final PrivateKey key;
    NativeIdentity() throws Exception{
        KeyStore store=KeyStore.getInstance("AndroidKeyStore");store.load(null);
        if(!store.containsAlias(ALIAS)){
            KeyPairGenerator gen=KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC,"AndroidKeyStore");
            gen.initialize(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_SIGN|KeyProperties.PURPOSE_VERIFY)
                    .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1")).setDigests(KeyProperties.DIGEST_SHA256).build());
            gen.generateKeyPair();store.load(null);
        }
        key=(PrivateKey)store.getKey(ALIAS,null);
        pub=RoomCrypto.pub(store.getCertificate(ALIAS).getPublicKey());id=RoomCrypto.fingerprint(pub);
    }
    static byte[] challengeBytes(JSONObject c) throws Exception{
        String room=c.optString("room"),guest=c.optString("guest"),host=c.optString("host"),nonce=c.optString("nonce"),pair=c.optString("pair");
        if(!room.matches("[a-f0-9]{64}")||!guest.matches("[a-f0-9]{24}")||!host.matches("[a-f0-9]{24}")||guest.equals(host)||!nonce.matches("[A-Za-z0-9_-]{22}")||(!pair.isEmpty()&&!pair.matches("[A-Za-z0-9_-]{87}"))||c.length()!=(pair.isEmpty()?4:5))throw new GeneralSecurityException("Invalid device challenge");
        if(!pair.isEmpty())RoomCrypto.key(pair);
        return RoomCrypto.utf("DropBridge/device/v1|"+room+"|"+guest+"|"+host+"|"+nonce+(pair.isEmpty()?"":"|short|"+pair));
    }
    String sign(JSONObject c) throws Exception{
        Signature s=Signature.getInstance("SHA256withECDSA");s.initSign(key);s.update(challengeBytes(c));
        return RoomCrypto.b64(RoomCrypto.signatureRaw(s.sign()));
    }
    static boolean verify(String pub,JSONObject c,String signature){
        try{return RoomCrypto.verify(pub,challengeBytes(c),signature);}catch(Exception e){return false;}
    }
}
