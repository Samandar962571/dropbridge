import test from 'node:test';
import assert from 'node:assert/strict';
import {randomId,roomFromSecret,keyMaterial,makeIdentity,proof,peerKey,pack,unpack,b64ToBytes,bytesToB64,packChunk,unpackChunk,CHUNK_SIZE} from '../web/crypto.js';
test('private invite, pairwise ECDH, authenticated ciphertext',async()=>{
 const code=randomId(),room=await roomFromSecret(code),material=await keyMaterial(code);
 assert.equal(code.length,22);assert.equal(room.length,64);
 const a=await makeIdentity(),b=await makeIdentity(),c=await makeIdentity();
 const pa=await proof(material.hmac,room,'a',a.pub),pb=await proof(material.hmac,room,'b',b.pub);
 const ka=await peerKey(a,material,room,'a','b',b.pub,pb),kb=await peerKey(b,material,room,'b','a',a.pub,pa);
 const payload={t:'text',text:'secret game invite',id:randomId()};
 const envelope=await pack(ka,room,'a','b',payload);
 assert.notEqual(envelope,await pack(ka,room,'a','b',payload));
 assert.deepEqual(await unpack(kb,room,'a','b',envelope),payload);
 await assert.rejects(unpack(kb,room,'b','a',envelope));
 const bad=b64ToBytes(envelope);bad[bad.length-1]^=1;
 await await assert.rejects(unpack(kb,room,'a','b',bytesToB64(bad)));
 await assert.rejects(peerKey(a,material,room,'a','b',c.pub,pb));
 const pc=await proof(material.hmac,room,'c',c.pub);
 const kc=await peerKey(a,material,room,'a','c',c.pub,pc);
 await assert.rejects(unpack(kc,room,'a','b',envelope));
 await assert.rejects(roomFromSecret('short'));
});

test('Binary chunk authenticated, bounded and byte-exact; no double base64',async()=>{
 const code=randomId(),room=await roomFromSecret(code),material=await keyMaterial(code);
 const a=await makeIdentity(),b=await makeIdentity();
 const pa=await proof(material.hmac,room,'a',a.pub),pb=await proof(material.hmac,room,'b',b.pub);
 const ka=await peerKey(a,material,room,'a','b',b.pub,pb),kb=await peerKey(b,material,room,'b','a',a.pub,pa);
 const data=crypto.getRandomValues(new Uint8Array(CHUNK_SIZE)),id=randomId(),seq=123;
 const frame=await packChunk(ka,room,'a','b',id,seq,data);
 assert.equal(frame.byteLength,CHUNK_SIZE+49);
 assert.deepEqual(await unpackChunk(kb,room,'a','b',frame),{id,seq,data});
 const altered=frame.slice();altered[20]^=1;
 await assert.rejects(unpackChunk(kb,room,'a','b',altered));
 await assert.rejects(unpackChunk(kb,room,'b','a',frame));
 await assert.rejects(packChunk(ka,room,'a','b',id,0,new Uint8Array(CHUNK_SIZE+1)));
});

test('short invitation shared key, SAS and encrypted secret',async()=>{
 const {shortPairKey,makeIdentity,pack,unpack}=await import('../web/crypto.js');
 const a=await makeIdentity(),b=await makeIdentity(),room='a'.repeat(64);
 const ak=await shortPairKey(a,b.pub,room,'host','guest',a.pub,b.pub),bk=await shortPairKey(b,a.pub,room,'host','guest',a.pub,b.pub);
 assert.equal(ak.sas,bk.sas);assert.match(ak.sas,/^\d{6}$/);
 const enc=await pack(ak.key,room,'host','guest',{secret:'invite'});
 assert.deepEqual(await unpack(bk.key,room,'host','guest',enc),{secret:'invite'});
 const wrong=await shortPairKey(b,a.pub,'b'.repeat(64),'host','guest',a.pub,b.pub);
 await assert.rejects(()=>unpack(wrong.key,room,'host','guest',enc));
});
