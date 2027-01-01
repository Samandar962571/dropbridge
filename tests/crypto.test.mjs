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

test('bounded direct batch preserves sequence, partial final block and encrypted integrity',async()=>{
 const {prepareDirectBatch,DIRECT_BATCH}=await import('../web/transfer.js');
 const {CHUNK_SIZE,packChunk,unpackChunk,randomId}=await import('../web/crypto.js');
 const key=await crypto.subtle.generateKey({name:'AES-GCM',length:256},false,['encrypt','decrypt']);
 const id=randomId(),parts=Array.from({length:18},(_,i)=>new Uint8Array(i===17?17:CHUNK_SIZE).fill(i));
 const file=new Blob(parts),encode=async(n,data)=>{
  await new Promise(r=>setTimeout(r,(18-n)*2));
  return packChunk(key,'room','sender','receiver',id,n,data);
 };
 const batch=await prepareDirectBatch(file,0,64,encode);
 assert.equal(batch.length,DIRECT_BATCH);
 for(let i=0;i<batch.length;i++){
  const item=await unpackChunk(key,'room','sender','receiver',batch[i]);
  assert.equal(item.seq,i);assert.deepEqual(item.data,parts[i]);
 }
 const tail=await prepareDirectBatch(file,DIRECT_BATCH,64,encode);
 assert.equal(tail.length,2);
 for(let i=0;i<tail.length;i++){
  const item=await unpackChunk(key,'room','sender','receiver',tail[i]);
  assert.equal(item.seq,i+DIRECT_BATCH);assert.deepEqual(item.data,parts[i+DIRECT_BATCH]);
 }
 assert.equal((await prepareDirectBatch(file,0,1,encode)).length,1);
 await assert.rejects(prepareDirectBatch(file,18,64,encode));
});

import {verifyDevice,browserFileTrust,browserRememberFileDevice,browserForgetFileDevice} from '../web/device_identity.js';
test('remembered file identity requires exact fresh ECDH-bound proof; revocation removes trust',async()=>{
 const keys=await crypto.subtle.generateKey({name:'ECDSA',namedCurve:'P-256'},false,['sign','verify']);
 const pub=bytesToB64(new Uint8Array(await crypto.subtle.exportKey('raw',keys.publicKey)));
 const challenge={room:'a'.repeat(64),host:'b'.repeat(24),guest:'c'.repeat(24),nonce:randomId(),pair:(await makeIdentity()).pub};
 const message='DropBridge/device/v1|'+challenge.room+'|'+challenge.guest+'|'+challenge.host+'|'+challenge.nonce+'|short|'+challenge.pair;
 const sig=bytesToB64(new Uint8Array(await crypto.subtle.sign({name:'ECDSA',hash:'SHA-256'},keys.privateKey,new TextEncoder().encode(message))));
 const data=new Map(),old=Object.getOwnPropertyDescriptor(globalThis,'localStorage');
 Object.defineProperty(globalThis,'localStorage',{configurable:true,value:{getItem:k=>data.get(k)??null,setItem:(k,v)=>data.set(k,v)}});
 try{
  const first=await verifyDevice(pub,challenge,sig);assert.equal(first.valid,true);assert.equal(first.trusted,false);
  browserRememberFileDevice(first.id,'My PC');assert.deepEqual(browserFileTrust(),[{id:first.id,name:'My PC'}]);
  assert.equal((await verifyDevice(pub,challenge,sig)).trusted,true);
  assert.equal((await verifyDevice(pub,{...challenge,pair:(await makeIdentity()).pub},sig)).valid,false);
  assert.equal((await verifyDevice(pub,{...challenge,nonce:randomId()},sig)).valid,false);
  const other=await crypto.subtle.generateKey({name:'ECDSA',namedCurve:'P-256'},false,['sign','verify']);
  assert.equal((await verifyDevice(bytesToB64(new Uint8Array(await crypto.subtle.exportKey('raw',other.publicKey))),challenge,sig)).valid,false);
  browserForgetFileDevice(first.id);assert.equal((await verifyDevice(pub,challenge,sig)).trusted,false);
 }finally{if(old)Object.defineProperty(globalThis,'localStorage',old);else delete globalThis.localStorage}
});
