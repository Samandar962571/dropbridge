import {bytesToB64,b64ToBytes,utf8,digest} from './crypto.js';
const challengeText=c=>'DropBridge/device/v1|'+c.room+'|'+c.guest+'|'+c.host+'|'+c.nonce+(c.pair?'|short|'+c.pair:'');
const validChallenge=c=>c&&/^[a-f0-9]{64}$/.test(c.room)&&/^[a-f0-9]{24}$/.test(c.guest)&&/^[a-f0-9]{24}$/.test(c.host)&&c.guest!==c.host&&/^[A-Za-z0-9_-]{22}$/.test(c.nonce)&&(!c.pair||/^[A-Za-z0-9_-]{87}$/.test(c.pair));
function openDB(){
 return new Promise((resolve,reject)=>{
  const r=indexedDB.open('DropBridge-device-v1',1);
  r.onupgradeneeded=()=>r.result.createObjectStore('identity');
  r.onsuccess=()=>resolve(r.result);r.onerror=()=>reject(r.error);
 });
}
function read(db,keyName="key"){
 return new Promise((resolve,reject)=>{
  const req=db.transaction('identity','readonly').objectStore('identity').get(keyName);
  req.onsuccess=()=>resolve(req.result);req.onerror=()=>reject(req.error);
 });
}
function put(db,value,keyName="key"){
 return new Promise((resolve,reject)=>{
  const tx=db.transaction('identity','readwrite');tx.objectStore('identity').put(value,keyName);
  tx.oncomplete=resolve;tx.onerror=()=>reject(tx.error);tx.onabort=()=>reject(tx.error);
 });
}
let identityPromise=null;
export function browserDevice(){
 if(!identityPromise)identityPromise=(async()=>{
  const db=await openDB();
  try{
   let key=await read(db);
   if(!key){
    key=await crypto.subtle.generateKey({name:'ECDSA',namedCurve:'P-256'},false,['sign','verify']);
    await put(db,key);
   }
   const pub=bytesToB64(new Uint8Array(await crypto.subtle.exportKey('raw',key.publicKey)));
   const id=Array.from(await digest(b64ToBytes(pub)),b=>b.toString(16).padStart(2,'0')).join('');
   return {pub,id,sign:async c=>{
    if(!validChallenge(c))throw Error('Invalid device challenge');
    return bytesToB64(new Uint8Array(await crypto.subtle.sign({name:'ECDSA',hash:'SHA-256'},key.privateKey,utf8(challengeText(c)))));
   }};
  }finally{db.close()}
 })().catch(e=>{identityPromise=null;throw e});
 return identityPromise;
}

// Browser-local trust: store only public device fingerprints + display names.
// A successful fresh signature is required before an identity is trusted.
const FILE_TRUST_KEY='dropbridge-file-trust-v1';
export async function verifyDevice(pub,c,signature){
 try{
  if(!validChallenge(c)||typeof pub!=='string'||! /^[A-Za-z0-9_-]{87}$/.test(pub)||typeof signature!=='string'||! /^[A-Za-z0-9_-]{86}$/.test(signature))return {valid:false};
  const raw=b64ToBytes(pub),sig=b64ToBytes(signature);
  if(raw.length!==65||sig.length!==64||bytesToB64(raw)!==pub||bytesToB64(sig)!==signature)return {valid:false};
  const key=await crypto.subtle.importKey('raw',raw,{name:'ECDSA',namedCurve:'P-256'},false,['verify']);
  if(!await crypto.subtle.verify({name:'ECDSA',hash:'SHA-256'},key,sig,utf8(challengeText(c))))return {valid:false};
  const id=Array.from(await digest(raw),b=>b.toString(16).padStart(2,'0')).join('');
  return {valid:true,id,trusted:browserFileTrust().some(d=>d.id===id)};
 }catch{return {valid:false}}
}
export function browserFileTrust(){
 try{
  const raw=JSON.parse(localStorage.getItem(FILE_TRUST_KEY)||'[]');
  if(!Array.isArray(raw))return [];
  return raw.filter(d=>typeof d?.id==='string'&&/^[a-f0-9]{64}$/.test(d.id)&&typeof d.name==='string').slice(0,100).map(d=>({id:d.id,name:d.name.slice(0,32)}))
 }catch{return []}
}
export function browserRememberFileDevice(id,name){
 if(!/^[a-f0-9]{64}$/.test(id)||typeof name!=='string')throw Error('Invalid device');
 const records=browserFileTrust().filter(d=>d.id!==id);
 if(records.length>=100)throw Error('Remembered devices full');
 records.push({id,name:name.slice(0,32)});localStorage.setItem(FILE_TRUST_KEY,JSON.stringify(records));
}
export function browserForgetFileDevice(id){
 localStorage.setItem(FILE_TRUST_KEY,JSON.stringify(browserFileTrust().filter(d=>d.id!==id)))
}


// Pair capabilities are stored beside the non-extractable device key in
// IndexedDB, not in public URLs or localStorage. A handle alone authorizes
// nothing: remembered PIN login still needs both stable-key signatures.
const PAIRS_KEY='trusted-pairs-v1';
const validPairRecord=d=>d&&typeof d.id==='string'&&/^[a-f0-9]{64}$/.test(d.id)&&typeof d.name==='string'&&typeof d.pub==='string'&&/^[A-Za-z0-9_-]{87}$/.test(d.pub)&&typeof d.handle==='string'&&/^[a-f0-9]{64}$/.test(d.handle)&&['host','guest'].includes(d.role)&&typeof d.base==='string'&&d.base.length<=200;
export async function browserPairTrust(){
 const db=await openDB();
 try{const records=await read(db,PAIRS_KEY);return Array.isArray(records)?records.filter(d=>validPairRecord(d)&&browserFileTrust().some(t=>t.id===d.id)).slice(0,200):[]}finally{db.close()}
}
async function changePairs(change){
 const db=await openDB();
 try{return await new Promise((resolve,reject)=>{
  const tx=db.transaction('identity','readwrite'),store=tx.objectStore('identity'),r=store.get(PAIRS_KEY);let result;
  r.onsuccess=()=>{try{const records=Array.isArray(r.result)?r.result.filter(validPairRecord):[];result=change(records);store.put(result,PAIRS_KEY)}catch(e){reject(e);tx.abort()}};
  tx.oncomplete=()=>resolve(result);tx.onerror=()=>reject(tx.error);tx.onabort=()=>reject(tx.error||Error('Pair store update cancelled'))
 })}finally{db.close()}
}
export async function browserRememberPair(pub,challenge,signature,name,handle,role,base){
 const proof=await verifyDevice(pub,challenge,signature);
 const item={id:proof.id,name:String(name).slice(0,32),pub,handle,role,base};
 if(!proof.valid||!validPairRecord(item))throw Error('Device pair proof invalid');
 await changePairs(records=>{
  const list=records.filter(d=>!(d.id===item.id&&d.role===item.role&&d.base===item.base));
  if(list.length>=200)throw Error('Remembered pairs full');return [...list,item]
 });
 browserRememberFileDevice(proof.id,item.name);return item;
}
export async function browserForgetPair(id){await changePairs(records=>records.filter(d=>d.id!==id));browserForgetFileDevice(id)}
