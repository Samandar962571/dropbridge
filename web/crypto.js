const enc=new TextEncoder(),dec=new TextDecoder();
export const utf8=s=>enc.encode(s);
export const bytesToB64=b=>{let s='';for(let i=0;i<b.length;i+=8192)s+=String.fromCharCode(...b.subarray(i,i+8192));return btoa(s).replace(/\+/g,'-').replace(/\//g,'_').replace(/=+$/,'')};
export const b64ToBytes=s=>{if(typeof s!=='string'||!/^[A-Za-z0-9_-]*$/.test(s))throw Error('Invalid encoding');const t=atob(s.replace(/-/g,'+').replace(/_/g,'/'));return Uint8Array.from(t,c=>c.charCodeAt(0))};
export const randomId=(n=16)=>bytesToB64(crypto.getRandomValues(new Uint8Array(n)));
export async function digest(b){return new Uint8Array(await crypto.subtle.digest('SHA-256',b))}
export async function roomFromSecret(secret){const b=b64ToBytes(secret);if(b.length!==16||bytesToB64(b)!==secret)throw Error('Use the full invitation code.');return Array.from(await digest(b),b=>b.toString(16).padStart(2,'0')).join('')}
export async function keyMaterial(secret){const raw=b64ToBytes(secret);return {hmac:await crypto.subtle.importKey('raw',raw,{name:'HMAC',hash:'SHA-256'},false,['sign','verify']),salt:await digest(raw)}}
export async function makeIdentity(){const kp=await crypto.subtle.generateKey({name:'ECDH',namedCurve:'P-256'},false,['deriveBits']);return {privateKey:kp.privateKey,pub:bytesToB64(new Uint8Array(await crypto.subtle.exportKey('raw',kp.publicKey)))}}
const binding=(room,id,pub)=>utf8('DropBridge/key/v1|'+room+'|'+id+'|'+pub);
export async function proof(key,room,id,pub){return bytesToB64(new Uint8Array(await crypto.subtle.sign('HMAC',key,binding(room,id,pub))))}
export async function peerKey(identity,material,room,me,other,remote,tag){
 if(!await crypto.subtle.verify('HMAC',material.hmac,b64ToBytes(tag),binding(room,other,remote)))throw Error('Peer verification failed');
 const pub=await crypto.subtle.importKey('raw',b64ToBytes(remote),{name:'ECDH',namedCurve:'P-256'},false,[]);
 const shared=await crypto.subtle.deriveBits({name:'ECDH',public:pub},identity.privateKey,256);
 const base=await crypto.subtle.importKey('raw',shared,'HKDF',false,['deriveKey']);
 return crypto.subtle.deriveKey({name:'HKDF',hash:'SHA-256',salt:material.salt,info:utf8('DropBridge/pair/v1|'+room+'|'+[me,other].sort().join('|'))},base,{name:'AES-GCM',length:256},false,['encrypt','decrypt']);
}
function aad(room,from,to){return utf8('DropBridge/data/v1|'+room+'|'+from+'|'+to)}
export async function pack(key,room,from,to,payload){
 const iv=crypto.getRandomValues(new Uint8Array(12));
 const cipher=new Uint8Array(await crypto.subtle.encrypt({name:'AES-GCM',iv,additionalData:aad(room,from,to)},key,utf8(JSON.stringify(payload))));
 const out=new Uint8Array(12+cipher.length);out.set(iv);out.set(cipher,12);return bytesToB64(out);
}
export async function unpack(key,room,from,to,encoded){
 const raw=b64ToBytes(encoded);if(raw.length<29||raw.length>95000)throw Error('Invalid frame');
 const result=await crypto.subtle.decrypt({name:'AES-GCM',iv:raw.slice(0,12),additionalData:aad(room,from,to)},key,raw.slice(12));
 return JSON.parse(dec.decode(result));
}

// Binary file payload. Control messages keep the existing authenticated JSON.
// [0xD2 | transfer ID (16) | seq (4, big endian) | IV (12) | GCM ciphertext+tag]
export const CHUNK_SIZE=48*1024;
const CHUNK_HEADER=21, NONCE=12, CHUNK_TAG=16;
function chunkAAD(room,from,to,header){
 const context=utf8('DropBridge/chunk/v2|'+room+'|'+from+'|'+to+'|');
 const bytes=new Uint8Array(context.length+header.length);bytes.set(context);bytes.set(header,context.length);return bytes;
}
export async function packChunk(key,room,from,to,id,seq,data){
 const raw=b64ToBytes(id);
 if(raw.length!==16||bytesToB64(raw)!==id||!Number.isInteger(seq)||seq<0||seq>0xffffffff||!(data instanceof Uint8Array)||data.length<1||data.length>CHUNK_SIZE)throw Error('Invalid chunk');
 const header=new Uint8Array(CHUNK_HEADER);header[0]=0xD2;header.set(raw,1);new DataView(header.buffer).setUint32(17,seq);
 const iv=crypto.getRandomValues(new Uint8Array(NONCE));
 const cipher=new Uint8Array(await crypto.subtle.encrypt({name:'AES-GCM',iv,additionalData:chunkAAD(room,from,to,header)},key,data));
 const wire=new Uint8Array(CHUNK_HEADER+NONCE+cipher.length);wire.set(header);wire.set(iv,CHUNK_HEADER);wire.set(cipher,CHUNK_HEADER+NONCE);return wire;
}
export async function unpackChunk(key,room,from,to,wire){
 const bytes=wire instanceof Uint8Array?wire:new Uint8Array(wire);
 if(bytes.length<CHUNK_HEADER+NONCE+CHUNK_TAG+1||bytes.length>CHUNK_HEADER+NONCE+CHUNK_TAG+CHUNK_SIZE||bytes[0]!==0xD2)throw Error('Invalid chunk frame');
 const header=bytes.subarray(0,CHUNK_HEADER),id=bytesToB64(header.subarray(1,17)),seq=new DataView(header.buffer,header.byteOffset,header.byteLength).getUint32(17);
 const data=new Uint8Array(await crypto.subtle.decrypt({name:'AES-GCM',iv:bytes.subarray(CHUNK_HEADER,CHUNK_HEADER+NONCE),additionalData:chunkAAD(room,from,to,header)},key,bytes.subarray(CHUNK_HEADER+NONCE)));
 return {id,seq,data};
}

// Short code only locates a pending host. The full random invite stays
// end-to-end encrypted; the users must compare a six-digit SAS in person.
export async function shortPairKey(identity, remote, room, host, guest, hostPub, guestPub) {
 const pub=await crypto.subtle.importKey('raw',b64ToBytes(remote),{name:'ECDH',namedCurve:'P-256'},false,[]);
 const shared=await crypto.subtle.deriveBits({name:'ECDH',public:pub},identity.privateKey,256);
 const base=await crypto.subtle.importKey('raw',shared,'HKDF',false,['deriveKey','deriveBits']);
 const transcript=utf8('DropBridge/short/v1|'+room+'|'+host+'|'+guest+'|'+hostPub+'|'+guestPub);
 const salt=await digest(transcript);
 const options={name:'HKDF',hash:'SHA-256',salt,info:utf8('invite encryption')};
 const key=await crypto.subtle.deriveKey(options,base,{name:'AES-GCM',length:256},false,['encrypt','decrypt']);
 const check=new Uint8Array(await crypto.subtle.deriveBits({...options,info:utf8('human verification')},base,32));
 const sas=String(new DataView(check.buffer).getUint32(0)%1000000).padStart(6,'0');
 return {key,sas};
}
