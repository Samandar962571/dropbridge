import {initV3} from './v3-ui.js';
import {makeReceivedZip} from './bulk_zip.js';
import {randomId,roomFromSecret,keyMaterial,makeIdentity,proof,peerKey,pack,unpack,packChunk,unpackChunk,CHUNK_SIZE,bytesToB64,b64ToBytes,shortPairKey} from './crypto.js';
import {classifyPeer,roomMode} from './network.js';
import {prepareDirectBatch,eligibleAutoTargets,preferNativeLanRelay} from './transfer.js';
import {browserDevice,verifyDevice,browserFileTrust,browserRememberFileDevice,browserForgetFileDevice,browserPairTrust,browserRememberPair,browserForgetPair} from './device_identity.js';
const $=id=>document.getElementById(id), el=(tag,text,cls)=>{const e=document.createElement(tag);if(text!==undefined)e.textContent=text;if(cls)e.className=cls;return e};
const nativeToken=document.querySelector('meta[name="dropbridge-native-token"]')?.content||'';
const nativeBase=document.querySelector('meta[name="dropbridge-native-base"]')?.content||location.origin;
const isNative=!!nativeToken;
const nativeMode=document.querySelector('meta[name="dropbridge-native-mode"]')?.content||'';
let externalFiles=[],externalBusy=false,externalSignature='',externalFlow=null;
// A shell share is one-shot and never retargets itself after disconnect/cancel.
const externalSeen=new Set();
try{for(const id of JSON.parse(sessionStorage.getItem('dropbridge-shell-seen')||'[]'))if(typeof id==='string')externalSeen.add(id)}catch{}
async function externalApi(path,options={}){
 const response=await fetch('/native/external-share'+path,{...options,headers:{'X-DropBridge-Native':nativeToken,...options.headers}});
 if(!response.ok)throw Error('Local shared file unavailable. Choose it again.');return response
}
function localExternalFile(entry){
 return {externalId:entry.id,name:entry.name,size:entry.size,slice(start,end){
  const boundedEnd=Math.min(entry.size,end);
  return {arrayBuffer:async()=>{
    if(boundedEnd<=start)return new ArrayBuffer(0);
    const result=await externalApi('/file/'+encodeURIComponent(entry.id),{headers:{Range:'bytes='+start+'-'+(boundedEnd-1)}});
    if(result.status!==206)throw Error('Local file range unavailable');
    const data=await result.arrayBuffer();if(data.byteLength!==boundedEnd-start)throw Error('Local file changed');return data
  }}
 }}
}
async function removeExternalFile(id){
 await externalApi('/discard',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({id})});
 files=files.filter(f=>f.externalId!==id);renderFiles();await checkExternalFiles()
}
async function checkExternalFiles(){
 if(!isNative||externalBusy)return;externalBusy=true;
 try{
  const data=await (await externalApi('')).json();
  if(Number.isInteger(data.rejected)&&data.rejected>0){notice('Some Windows selections could not be queued. Choose ordinary local files or folders under 1 GiB, without links or special files.');await externalApi('/discard',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({clearRejected:true})}).catch(()=>{})}
  const next=Array.isArray(data.files)?data.files.filter(f=>f&&typeof f.id==='string'&&typeof f.name==='string'&&Number.isSafeInteger(f.size)&&f.size>=0&&f.size<=1073741824).slice(0,20):[];
  const sig=JSON.stringify(next);
  externalFiles=next;
  if(sig!==externalSignature){
   externalSignature=sig;renderExternalFiles();
   const fresh=next.filter(f=>!externalSeen.has(f.id));
   for(const f of fresh)externalSeen.add(f.id);try{sessionStorage.setItem('dropbridge-shell-seen',JSON.stringify([...externalSeen].slice(-100)))}catch{}
   if(fresh.length)queueExternalShare(fresh);
   if(externalFlow){externalFlow.ids=externalFlow.ids.filter(id=>next.some(f=>f.id===id));if(!externalFlow.ids.length)cancelExternalFlow()}
   renderExternalFiles();
  }
 }catch{}finally{externalBusy=false}
}
function renderExternalFiles(){
 for(const name of ['external-share-home','external-share-room']){$(name).hidden=!externalFiles.length}
 $('external-chat-ready').hidden=!externalFiles.length;
 $('external-cancel-auto').hidden=!externalFlow;$('external-qr-note').hidden=!externalFlow;
 updateExternalControls();
 $('external-count-home').textContent=externalFiles.length+' file'+(externalFiles.length===1?'':'s')+' ready to share';
 $('external-count-room').textContent=externalFiles.length+' local file'+(externalFiles.length===1?'':'s')+' ready to review';
 for(const id of ['external-list-home','external-list-room']){
  const list=$(id);list.replaceChildren();
  for(const f of externalFiles){const row=el('div',undefined,'file-row');row.append(el('span',f.name+' · '+bytes(f.size)),button('Remove',()=>removeExternalFile(f.id).catch(e=>notice(e.message)),'linkbtn'));list.append(row)}
 }
}
function updateExternalControls(){
 const targets=selected(),p=targets[0],sendButton=$('external-send');
 sendButton.disabled=!me||filesSending||uiPrefs.mode!=='normal'||!externalFiles.length||targets.length!==1;
 const autoReady=!!(p&&externalFlow?.peerId===p.id&&explicitSelection.has(p.id));
 const status=filesSending?'A file transfer is in progress.':!me?'Connect a recipient first.':targets.length!==1?'Select exactly one connected recipient in the list below.':!p.directShare?'Recipient capability not confirmed. Sending now will open the ordinary file draft for review, not start a transfer.':autoReady?'Automatic share ready. The intended receiver must approve.':'Ready to send directly. The receiver must approve.';
 setText($('external-auto-status'),externalFiles.length?status:'');
}
function sendExternalQueued(){
 // Clicking Send is a fresh, explicit choice of one authenticated current peer.
 // Never fall back to an older peer automatically; review its ordinary draft.
 const targets=selected();
 if(filesSending||uiPrefs.mode!=='normal'||targets.length!==1||!externalFiles.length)return notice('Select exactly one connected recipient.');
 if(!targets[0].directShare){addExternalDraft();return;}
 const batch=externalFiles.map(localExternalFile);
 cancelExternalFlow();
 return sendFiles(batch,targets,false,true);
}
function cancelExternalFlow(){if(externalFlow)clearTimeout(externalFlow.timer);externalFlow=null;renderExternalFiles()}
function startExternalSenderRoom(ids=externalFiles.map(f=>f.id)){
 if(!ids.length||me||externalFlow||$('setup').hidden)return;
 changeMode('normal',false);createPreferredRoom(false,ids)
}
function queueExternalShare(entries){
 const ids=entries.map(f=>f.id);
 // Never replace the first approved batch while a room is opening.
 if(externalFlow){notice('More files are ready to review; the pending share will not expand automatically.');return}
 // A shell-selected share may open a fresh QR room. An invitation already
 // being joined or a reconnect takes precedence; keep files for manual review.
 if(!me&&!rejoining&&!$('setup').hidden&&$('invite-banner').hidden&&!$('code').value.trim()){
  startExternalSenderRoom(ids);return
 }
 if(!me){notice('Files from Windows are ready. Review after connecting.');return}
 const targets=eligibleAutoTargets(selected(),explicitSelection,peers);
 externalFlow={ids,peerId:targets.length===1?targets[0].id:null,awaitApproval:host&&targets.length!==1};
 changeMode('normal');
 if(externalFlow.awaitApproval){
  // The prior session may be on Home/Send (or have a collapsed QR).
  // Reopen the scanner-ready invitation before any receiver is chosen.
  setQR(true);window.DropBridgeLayout?.show('devices');
  notice('Scan this QR and approve the intended receiver. Files will be offered automatically.');
  requestAnimationFrame(()=>{if(externalFlow?.awaitApproval&&!externalFlow.peerId)$('qr-toggle').scrollIntoView({block:'nearest',behavior:'instant'})});
 }else if(!externalFlow.peerId){
  window.DropBridgeLayout?.show('send');notice('Select exactly one connected receiver for these Windows files.');
 }else window.DropBridgeLayout?.show('send');
 renderExternalFiles();maybeSendExternal();
}
function bindExternalPeer(id){
 if(externalFlow?.awaitApproval&&!externalFlow.peerId)externalFlow.peerId=id;
}
function selectExternalTarget(){
 if(!externalFlow||externalFlow.peerId)return;
 const targets=eligibleAutoTargets(selected(),explicitSelection,peers);
 if(targets.length===1){externalFlow.peerId=targets[0].id;maybeSendExternal()}
}
function maybeSendExternal(){
 const flow=externalFlow,p=flow&&peers.get(flow.peerId);
 if(!flow||!p?.key||!explicitSelection.has(p.id)||filesSending||uiPrefs.mode==='clipboard')return;
 if(!p.directShare){
  if(!flow.timer)flow.timer=setTimeout(()=>{if(externalFlow===flow){cancelExternalFlow();notice('Recipient needs an updated DropBridge for automatic direct sharing. Files remain in your queue; use ordinary Send manually if intended.')}},15000);
  return;
 }
 const chosen=flow.ids.map(id=>externalFiles.find(f=>f.id===id)).filter(Boolean).map(localExternalFile);
 cancelExternalFlow(); // consume before async work; no duplicate sends or retry-on-reconnect
 if(chosen.length)sendFiles(chosen,[p],true,true);
}
function addExternalDraft(){
 cancelExternalFlow();
 if(!me){notice('Create or join a private room first. Files stay in your Windows queue.');return}
 changeMode('normal');window.DropBridgeLayout?.show('send');
 const seen=new Set(files.map(f=>f.externalId).filter(Boolean));
 for(const f of externalFiles)if(!seen.has(f.id)&&files.length<20)files.push(localExternalFile(f));
 renderFiles();notice('Review the draft and press Send selected files. Older receivers use ordinary transfers and may auto-accept according to their settings.')
}
function startReceiveDirect(){changeMode('normal',false);createPreferredRoom()}
const PUBLIC_BASE='https://dropbridge-6oq8.onrender.com';
let startNearbyVisible=false,nearbyBusy=false;
const NEARBY_PENDING='dropbridge-nearby-pending-v1';
function nearbyAddress(address){
 return typeof address==='string'&&/^(?:10\.\d{1,3}|192\.168|172\.(?:1[6-9]|2\d|3[01]))\.\d{1,3}\.\d{1,3}$/.test(address)&&address.split('.').every(n=>Number(n)<=255)
}
function nearbyTicket(ticket){return typeof ticket==='string'&&/^[A-Za-z0-9_-]{43}$/.test(ticket)}
async function scanNearby(){
 if(!isNative||nearbyBusy||me||$('setup').hidden)return;
 nearbyBusy=true;$('nearby-scan').disabled=true;$('nearby-result').textContent='Looking for devices on this network…';
 try{
  const result=await nativeCall('nearby-scan'),list=$('nearby-devices');list.replaceChildren();
  const devices=Array.isArray(result.devices)?result.devices.filter(d=>d&&typeof d.name==='string'&&nearbyAddress(d.address)&&nearbyTicket(d.ticket)).slice(0,32):[];
  for(const d of devices){const row=button(d.name.slice(0,32)+' · '+d.address+' · Connect',()=>joinNearby(d),'secondary nearby-device');list.append(row)}
  $('nearby-result').textContent=devices.length?'Select a device to request a private connection.':'No discoverable nearby room. Start one on the other device and refresh.'
 }catch(e){$('nearby-result').textContent='Unable to scan the local network: '+e.message}
 finally{nearbyBusy=false;$('nearby-scan').disabled=false}
}
async function joinNearby(d){
 if(!nearbyAddress(d.address)||!nearbyTicket(d.ticket)||nearbyBusy||me||$('setup').hidden)return;
 nearbyBusy=true;
 try{
  await pairPrefsPending;await saveDeviceName();
  if(nativeMode==='join'&&new URL(nativeBase).hostname===d.address){await setup(false,d.ticket);return}
  sessionStorage.setItem(NEARBY_PENDING,JSON.stringify({kind:'join',address:d.address,ticket:d.ticket,expires:Date.now()+45000}));
  await nativeCall('mode-set',{mode:'join',address:d.address});location.replace('/')
 }catch(e){sessionStorage.removeItem(NEARBY_PENDING);notice(e.message)}finally{nearbyBusy=false}
}
async function createPreferredRoom(online=false,directShareIds=null){
 if(!isNative||!nativeMode){await setup(true,null,directShareIds);return}
 const create=$('create');if(create.disabled)return;
 create.disabled=true;
 try{
  await pairPrefsPending;await saveDeviceName();
  if(!online&&connectionPreference==='join'){notice('Enter the host address and join using Windows connection settings.');return}
  if(!online&&connectionPreference==='host'){
   if(nativeMode==='host'){await setup(true,null,directShareIds);return}
   const info=await nativeCall('mode-set',{mode:'host',address:$('native-adapter').value||null});
   sessionStorage.setItem(NEARBY_PENDING,JSON.stringify({kind:'auto-create',ids:directShareIds||[],expires:Date.now()+45000}));
   location.replace('/');return;
  }
  const info=online||connectionPreference==='online'||!uiPrefs.lanFirst?await nativeCall('online-room'):await nativeCall('auto-room');
  if(info.mode!==nativeMode){
   sessionStorage.setItem(NEARBY_PENDING,JSON.stringify({kind:online||!uiPrefs.lanFirst?'online-create':'auto-create',ids:directShareIds||[],expires:Date.now()+45000}));
   location.replace('/');return
  }
  await setup(true,null,directShareIds)
 }catch(e){sessionStorage.removeItem(NEARBY_PENDING);notice(e.message||'Could not create room.')}
 finally{create.disabled=false}
}
async function hostNearby(){
 if(!isNative||nearbyBusy||me||$('setup').hidden)return;
 nearbyBusy=true;
 try{
  await pairPrefsPending;await saveDeviceName();
  if(nativeMode==='host'){startNearbyVisible=true;await setup(true);return}
  const info=await nativeCall('mode-info'),addresses=(info.adapters||[]).filter(a=>nearbyAddress(a.address));
  const address=addresses.find(a=>a.address===$('native-adapter').value)?.address||addresses[0]?.address;
  if(!address)throw Error('Connect to a private Wi-Fi or Ethernet network first.');
  sessionStorage.setItem(NEARBY_PENDING,JSON.stringify({kind:'host',expires:Date.now()+45000}));
  await nativeCall('mode-set',{mode:'host',address});location.replace('/')
 }catch(e){sessionStorage.removeItem(NEARBY_PENDING);notice(e.message)}finally{nearbyBusy=false}
}
async function setNearbyVisible(visible){
 if(!isNative||nativeMode!=='host'||!host||!room)return;
 const g=generation;$('nearby-visible').disabled=true;$('nearby-visible-status').textContent=visible?'Starting nearby discovery…':'Hiding this room…';
 try{const result=await nativeCall('nearby-visible',{visible,room});if(g!==generation)return;$('nearby-visible').checked=result.visible===true;$('nearby-visible-status').textContent=result.visible?'Visible to nearby devices. Verify and approve new connections.':'Not visible in nearby discovery.'}
 catch(e){if(g===generation){$('nearby-visible').checked=false;$('nearby-visible-status').textContent='Discovery unavailable: '+e.message}}
 finally{$('nearby-visible').disabled=false}
}
function restoreNearbyAction(){
 if(!isNative)return false;
 let action;try{action=JSON.parse(sessionStorage.getItem(NEARBY_PENDING)||'null');sessionStorage.removeItem(NEARBY_PENDING)}catch{return false}
 if(!action||action.expires<Date.now())return false;
 if(action.kind==='auto-create'&&nativeMode==='host'){setup(true,null,Array.isArray(action.ids)?action.ids:null);return true}
 if(action.kind==='online-create'&&nativeMode==='online'){setup(true,null,Array.isArray(action.ids)?action.ids:null);return true}
 if(action.kind==='host'&&nativeMode==='host'){startNearbyVisible=true;setup(true);return true}
 if(action.kind==='join'&&nativeMode==='join'&&new URL(nativeBase).hostname===action.address&&nearbyTicket(action.ticket)){setup(false,action.ticket);return true}
 return false
}
let nativeSendPeers=new Set(),nativeReceivePeers=new Set(),nativePolling=false,nativeEpoch=0,nativeControl=Promise.resolve(),nativeConfiguring=0;
let joinIdentity=null,pendingGuestId=null,allowRememberedAuto=true;
const pendingTrust=new Map(),pausedFileTrust=new Set(),forgottenFileTrust=new Set();
let shareHostIdentity=false;
let selectedTrustedHost=null,trustedRegisterTimer=null,trustedRegisterEpoch=0,registeredPairs=[];
const PAIR_PREFS_KEY='dropbridge-pair-preferences-v1';
let pairPrefsPending=Promise.resolve();
function loadPairPrefs(){
 const defaults={remember:true,shareIdentity:true,autoApprove:true};
 if(isNative){
  for(const [key,meta] of Object.entries({remember:'dropbridge-native-remember',shareIdentity:'dropbridge-native-share-identity',autoApprove:'dropbridge-native-auto-approve'})){
   const value=document.querySelector('meta[name="'+meta+'"]')?.content;
   if(value==='false'||value==='true')defaults[key]=value==='true'
  }
 }else try{const saved=JSON.parse(localStorage.getItem(PAIR_PREFS_KEY)||'{}');for(const key of Object.keys(defaults))if(typeof saved[key]==='boolean')defaults[key]=saved[key]}catch{}
 return defaults
}
let pairPrefs=loadPairPrefs();
const UI_PREFS_KEY='dropbridge-workspace-prefs-v1';
function loadUiPrefs(){
 if(isNative){const mode=document.querySelector('meta[name="dropbridge-native-workspace-mode"]')?.content,files=document.querySelector('meta[name="dropbridge-native-auto-files"]')?.content,send=document.querySelector('meta[name="dropbridge-native-auto-send"]')?.content;return {mode:['normal','chat','clipboard'].includes(mode)?mode:'normal',autoFiles:files!=='false',autoSend:send==='true',autoTransfers:document.querySelector('meta[name="dropbridge-native-auto-transfers"]')?.content!=='false',lanFirst:document.querySelector('meta[name="dropbridge-native-lan-first"]')?.content!=='false',connectionChoice:document.querySelector('meta[name="dropbridge-native-connection-choice"]')?.content}}
 try{const l=JSON.parse(localStorage.getItem(UI_PREFS_KEY)||'{}');return {mode:['normal','chat','clipboard'].includes(l.mode)?l.mode:'normal',autoFiles:l.autoFiles!==false,autoSend:l.autoSend===true,autoTransfers:l.autoTransfers!==false,lanFirst:l.lanFirst!==false,connectionChoice:l.connectionChoice}}catch{return {mode:'normal',autoFiles:true,autoSend:false,autoTransfers:true,lanFirst:true}}
}
const uiPrefs=loadUiPrefs();
let connectionPreference=(isNative?['auto','online','host','join']:['auto','online','lan']).includes(uiPrefs.connectionChoice)?uiPrefs.connectionChoice:uiPrefs.lanFirst?'auto':'online';
const PENDING_CONNECTION='dropbridge-next-connection-v1';
function pendingConnection(){try{const v=localStorage.getItem(PENDING_CONNECTION);return ['auto','online','host','join'].includes(v)?v:null}catch{return null}}
function savePendingConnection(value){try{if(value)localStorage.setItem(PENDING_CONNECTION,value);else localStorage.removeItem(PENDING_CONNECTION)}catch{}}
async function applyPendingNativeConnection(){
 const value=pendingConnection();if(!isNative||!value||!$('room').hidden||!$('waiting').hidden)return;
 if(value==='join'&&!$('native-address').value.trim()){
  $('create').disabled=false;$('join').disabled=false;
  $('native-identity').open=true;$('native-mode-controls').open=true;$('native-mode-select').value='join';
  $('native-address-row').hidden=false;$('native-adapter-row').hidden=true;return;
 }
 for(let attempt=0;attempt<5;attempt++){
  try{
   await nativeCall('mode-set',{mode:value,address:value==='host'?$('native-adapter').value||null:value==='join'?$('native-address').value.trim():null});
   await nativeCall('workspace-preferences-set',{connectionChoice:value});
   savePendingConnection(null);location.replace('/');return;
  }catch(e){if(attempt===4){$('create').disabled=false;$('join').disabled=false;notice('Next connection mode could not be applied: '+e.message);return}await sleep(700)}
 }
}
async function changeConnectionPreference(value){
 const allowed=isNative?['auto','online','host','join']:['auto','online','lan'];
 if(!allowed.includes(value))throw Error('Invalid connection mode');
 if(isNative){
  if(!$('room').hidden){
   savePendingConnection(value);connectionPreference=value;
   notice('Saved for the next room. Current room stays connected.');return;
  }
  if(value==='join'&&!$('native-address').value.trim()){
   $('native-identity').open=true;$('native-mode-controls').open=true;
   $('native-mode-select').value='join';$('native-address-row').hidden=false;$('native-adapter-row').hidden=true;
   $('native-address').focus();throw Error('Enter the host private IPv4 in Windows connection settings, then apply Join LAN.');
  }
  await pairPrefsPending.catch(()=>{});await saveDeviceName();
  await nativeCall('mode-set',{mode:value,address:value==='host'?$('native-adapter').value||null:value==='join'?$('native-address').value.trim():null});
  await nativeCall('workspace-preferences-set',{connectionChoice:value});
  savePendingConnection(null);connectionPreference=value;const code=$('code').value.trim();location.replace('/'+(validId(code)?'#join='+code:''));return;
 }
 connectionPreference=value;uiPrefs.connectionChoice=value;uiPrefs.lanFirst=value!=='online';saveUiPrefs();syncSettings();
 notice(!$('room').hidden?'Saved for the next connection.':value==='lan'?'LAN-first direct connection preferred.':value==='online'?'Online connection preferred.':'Automatic connection preference restored.');
}
const v3=initV3({isNative,nativeSave:!!document.querySelector('meta[name="dropbridge-native-save"]'),nativeCall,notice,getLan:()=>uiPrefs.lanFirst,
 setLan:async value=>changeConnectionPreference(value?'auto':'online'),setConnection:changeConnectionPreference,getConnection:()=>connectionPreference});
if(!isNative){const online=$('create-online');if(online)online.closest('details').hidden=true;}
function saveUiPrefs(){
 if(isNative){const snapshot={...uiPrefs};pairPrefsPending=pairPrefsPending.catch(()=>{}).then(()=>nativeCall('workspace-preferences-set',snapshot)).catch(()=>notice('Could not save the workspace preference.'))}
 else try{localStorage.setItem(UI_PREFS_KEY,JSON.stringify(uiPrefs))}catch{}
}
function setQR(expanded){$('qr').hidden=!expanded;$('qr-toggle').setAttribute('aria-expanded',String(expanded));$('qr-toggle-label').textContent=expanded?'− Hide QR':'▦ Show QR';$('invite-instructions').hidden=!expanded}
function syncSettings(){ $('lan-first').checked=connectionPreference!=='online'; $('auto-transfers').checked=uiPrefs.autoTransfers; $('auto-files').checked=uiPrefs.autoFiles; $('auto-send').checked=uiPrefs.autoSend; $('workspace-mode').value=uiPrefs.mode; $('chat-mode').value='chat'; }
function changeMode(mode,activate=true){
 if(!['normal','chat','clipboard'].includes(mode))return;
 if(mode!=='normal'&&externalFlow)cancelExternalFlow();
 uiPrefs.mode=mode;saveUiPrefs();syncSettings();
 document.body.dataset.workspaceMode=mode;
 $('room-description').textContent=mode==='clipboard'?'Send text and links, or sync clipboard with your devices':'Send files, links and text between your devices';
 $('send-panel').querySelector('h2').textContent=mode==='clipboard'?'Clipboard':'Send';
 if(mode==='clipboard')window.DropBridgeLayout?.show('send');
 if(me&&activate){if(mode==='chat')openChat();else if(chatVisible())closeChat(false)}
 renderPeers();enable()
}
function savePairPref(field,value){
 if(typeof value!=='boolean'||!(field in pairPrefs))return;
 pairPrefs[field]=value;
 if(isNative)pairPrefsPending=pairPrefsPending.catch(()=>{}).then(()=>nativeCall('pair-preferences-set',{[field]:value})).catch(()=>{notice('Could not save your connection preference.')});
 else try{localStorage.setItem(PAIR_PREFS_KEY,JSON.stringify(pairPrefs))}catch{}
}
function applyPairPrefs(){
 $('remember-join').checked=pairPrefs.remember;$('invite-remember').checked=pairPrefs.remember;
 $('host-file-identity').checked=pairPrefs.shareIdentity;
 $('trust-auto').checked=pairPrefs.autoApprove;$('web-trust-auto').checked=pairPrefs.autoApprove;
}

const validHandle=x=>typeof x==='string'&&/^[a-f0-9]{64}$/.test(x);
// A resume credential is issued only after approval and belongs to one
// browser tab's guest session. Never persist invitation secrets to localStorage.
const RESUME_STORAGE='dropbridge-guest-session-v1';
let resumeSession=null,rejoining=false,resumeDeadline=0,resumeAttempts=0,resumeTimer=null,resumeWatchdog=null,pingTimer=null;
let awayGuests=[];
const resumeTokenValid=token=>typeof token==='string'&&/^[A-Za-z0-9_-]{43}$/.test(token);
const peerIdValid=id=>typeof id==='string'&&/^[a-f0-9]{24}$/.test(id);

async function nativeCall(action,options={}){
 const res=await fetch('/native/clipboard',{method:'POST',headers:{'Content-Type':'application/json','X-DropBridge-Native':nativeToken},body:JSON.stringify({action,...options})});
 if(!res.ok){let error;try{error=(await res.json()).error}catch{}throw Error(error||'Windows service unavailable')}
 return res.json();
}
const IS_MOBILE=/Android|iPhone|iPad|Mobile/i.test(navigator.userAgent);
const MAX_MEMORY=(IS_MOBILE?128:256)*1024*1024,MAX_DIRECT=1024*1024*1024,MAX_RELAY=(isNative&&nativeBase.startsWith("http://")?1024:50)*1024*1024,CHUNK=CHUNK_SIZE,ACK_EVERY=8,WINDOW_DIRECT=96,WINDOW_LAN=64,WINDOW_RELAY=24,MAX_INBOX=100;
const CAN_SAVE=(isNative&&!!document.querySelector('meta[name="dropbridge-native-save"]'))||(typeof window.showSaveFilePicker==='function'&&isSecureContext);
const MAX_RECEIVE=CAN_SAVE?MAX_DIRECT:MAX_MEMORY;
let ws,room,secret,me,host=false,identity,material,config={stun:'',relayFileLimit:MAX_RELAY},generation=0;
const peers=new Map(),selection=new Set(),explicitSelection=new Set(),requests=new Map(),incoming=new Map(),outgoing=new Map(),urls=new Set(),seen=new Map(),completedIncoming=new Map();
let files=[],receivedBytes=0, noticeTimer, wsQueue=Promise.resolve(), localProof,textSending=false,filesSending=false;
const chatHistory=[],chatUnread=new Map(),chatTyping=new Map(),CHAT_MAX=250,CHAT_TEXT_MAX=4000;
let shortGuest=null,shortExpiry=null,shortRequestTimer=null;const shortHosts=new Map();
let chatTarget='all',chatSending=false,chatFilesBusy=false,typingAt=0,chatDraft=null,chatSelectionExplicit=false,chatExplicitPeers=new Set();
const chatTargets=()=>chatTarget==='all'?[...peers.values()].filter(p=>p.key):[peers.get(chatTarget)].filter(p=>p?.key);
const chatVisible=()=>!$('chat-screen').hidden;
function chatCount(){const n=[...chatUnread.values()].reduce((a,b)=>a+b,0);$('chat-unread').hidden=!n;$('chat-unread').textContent=n>99?'99+':String(n)}
function setText(node,value){if(node.textContent!==value)node.textContent=value}
function chatStatus(){
 const ts=chatTargets(),typing=[...chatTyping.values()].filter(x=>x.until>Date.now()&&x.target===chatTarget).map(x=>x.name);
 setText($('chat-status'),typing.length?typing.join(', ')+' typing…':ts.length?ts.length+' connected · encrypted · this room only':'No connected recipients');
 $('chat-send').disabled=chatSending||!ts.length||(!$('chat-input').value.trim()&&!chatDraft);$('chat-attach').disabled=!ts.length||chatFilesBusy;$('chat-media-picker').disabled=$('chat-attach').disabled;
}
function refreshChatTargets(){
 const select=$('chat-target');if(!select)return;
 if(chatTarget!=='all'&&!peers.get(chatTarget)?.key){chatTarget='all';chatSelectionExplicit=false;chatExplicitPeers.clear();clearChatDraft()}
 const opts=[el('option','Everyone in room')];opts[0].value='all';
 for(const p of peers.values())if(p.key){const o=el('option',p.name);o.value=p.id;opts.push(o)}
 for(const o of opts){const n=chatUnread.get(o.value)||0;if(n)o.textContent+=' ('+n+' new)'}
 select.replaceChildren(...opts);select.value=chatTarget;chatCount();chatStatus();
}
function renderChat(forceBottom=false){
 const box=$('chat-messages'),atBottom=box.scrollHeight-box.scrollTop-box.clientHeight<85;
 const items=chatHistory.filter(m=>m.target===chatTarget),wanted=new Set(items);
 // Preserve existing DOM nodes (and text selection) when acknowledgments arrive.
 for(const row of [...box.children])if(!wanted.has(row.chatMessage))row.remove();
 if(!items.length){box.append(el('p','No messages yet. Say hello!','chat-empty'));return}
 const rows=new Map([...box.children].map(row=>[row.chatMessage,row]));
 for(const m of items){
  let row=rows.get(m);
  if(!row){
   row=el('div',undefined,'chat-message'+(m.own?' own':''));row.chatMessage=m;
   const bubble=el('div',undefined,'chat-bubble');
   row.chatMeta=el('div',undefined,'chat-meta');
   if(chatTarget==='all')bubble.append(el('div',m.own?'You':m.name,'chat-sender'));
   bubble.append(el('div',m.text,'chat-text'));
   if(m.attachment){row.attachmentStatus=el('small',undefined,'chat-attachment-status');row.attachmentActions=el('div',undefined,'chat-attachment-actions');bubble.append(row.attachmentStatus,row.attachmentActions)}
   bubble.append(row.chatMeta);row.append(bubble);box.append(row);
  }
  const time=new Date(m.time).toLocaleTimeString([], {hour:'2-digit',minute:'2-digit'});
  const status=m.own&&!m.attachment?(m.acked.size===m.recipients.length?' · Delivered ✓':m.failed?' · Not delivered to all':' · '+m.acked.size+'/'+m.recipients.length+' delivered'):'';
  if(m.attachment)syncChatAttachment(row,m.attachment);
  setText(row.chatMeta,time+status)
 }
 if(forceBottom||atBottom)box.scrollTop=box.scrollHeight;
}
function syncChatAttachment(row,x){
 setText(row.attachmentStatus,x.status.textContent);
 // Only reconstruct controls when actual action nodes change. This keeps
 // chat focus stable during progress updates and delegates to the same
 // transfer actions rather than creating a second transfer.
 const actions=[...x.actions.children],prev=row.attachmentOriginalActions;
 if(prev&&actions.length===prev.length&&actions.every((a,i)=>a===prev[i]))return;
 row.attachmentOriginalActions=actions;
 row.attachmentActions.replaceChildren(...actions.filter(a=>['BUTTON','A'].includes(a.tagName)).map(a=>{
   if(a.tagName==='A'){const link=el('a',a.textContent);link.href=a.href;if(a.download)link.download=a.download;
    link.addEventListener('click',event=>{event.preventDefault();a.click()});return link}
   const proxy=button(a.textContent,()=>a.click(),a.className||'secondary');proxy.disabled=a.disabled;return proxy
 }))
}
function addChatAttachment(x,p,target,filename,own){
 const m={id:x.id||randomId(),target,text:'📎 '+filename,name:p.name,own,time:Date.now(),attachment:x};
 const observer=new MutationObserver(()=>{if(chatVisible()&&chatTarget===target)renderChat()});
 observer.observe(x.card,{childList:true,subtree:true,characterData:true});
 m.dispose=()=>observer.disconnect();addChat(m)
}
function openChat(){if(!me)return;$('chat-screen').hidden=false;document.body.classList.add('chat-open');chatUnread.delete(chatTarget);refreshChatTargets();renderChat(true);if(!IS_MOBILE)$('chat-input').focus()}
function closeChat(resetMode=true){if(!chatVisible())return;$('chat-screen').hidden=true;document.body.classList.remove('chat-open');if(resetMode&&uiPrefs.mode==='chat')changeMode('normal',false);$('chat-open').focus()}
function resetChat(){closeChat(false);for(const m of chatHistory)m.dispose?.();chatHistory.length=0;chatUnread.clear();chatTyping.clear();chatTarget='all';chatSelectionExplicit=false;chatExplicitPeers.clear();clearChatDraft();chatSending=false;chatFilesBusy=false;typingAt=0;$('chat-input').value='';$('chat-input').style.height='42px';$('chat-messages').replaceChildren();refreshChatTargets()}
function addChat(m){chatHistory.push(m);if(chatHistory.length>CHAT_MAX)chatHistory.shift()?.dispose?.();if(chatVisible()&&chatTarget===m.target){renderChat(m.own||false)}else if(!m.own){chatUnread.set(m.target,(chatUnread.get(m.target)||0)+1);refreshChatTargets()}}
function renderChatDraft(){
 $('chat-file-draft').hidden=!chatDraft;
 $('chat-file-draft-list').textContent=chatDraft?chatDraft.chosen.map(f=>f.name+' · '+bytes(f.size)).join(' | '):'';
 $('chat-file-draft-targets').textContent=chatDraft?'To '+chatDraft.targets.map(p=>p.name).join(', '):'';
 $('chat-file-draft-send').disabled=chatFilesBusy;
}
function clearChatDraft(){chatDraft=null;renderChatDraft();chatStatus()}
function chooseChatFiles(chosen){
 if(!chosen.length||chatFilesBusy)return;
 const targets=chatTargets(),target=chatTarget;
 if(!targets.length)return;
 if(targets.some(p=>!p.chatFiles)){notice('Every recipient must update DropBridge for chat attachments. Use normal Send for older clients.');return}
 const snapshot={chosen:chosen.slice(0,20),targets:targets.slice(),target};
 if(uiPrefs.autoSend&&(targets.length===1||(chatSelectionExplicit&&targets.length===chatExplicitPeers.size&&targets.every(p=>chatExplicitPeers.has(p.id))))){clearChatDraft();sendChatFiles(snapshot.chosen,snapshot.targets,snapshot.target)}
 else{chatDraft=snapshot;renderChatDraft();chatStatus()}
}
function commitChatDraft(){
 const draft=chatDraft;if(!draft||chatFilesBusy)return;
 if(draft.target!==chatTarget||draft.targets.some(p=>peers.get(p.id)!==p||!p.key)){clearChatDraft();notice('Chat recipients changed. Attach the files again.');return}
 clearChatDraft();sendChatFiles(draft.chosen,draft.targets,draft.target)
}
async function sendChatFiles(chosen,targets=chatTargets(),target=chatTarget){
 const g=generation;
 if(chatFilesBusy||!chosen.length||!targets.length)return;
 if(targets.some(p=>!p.chatFiles)){notice('Every recipient must update DropBridge for chat attachment approval. Use normal Send for older clients.');return}
 chatFilesBusy=true;chatStatus();
 try{await Promise.all(targets.map(async p=>{for(const f of chosen.slice(0,20)){if(g!==generation||peers.get(p.id)!==p)break;await offerFile(p,f,target==='all'?'all':'direct').catch(e=>notice(e.message))}}))}
 finally{if(g===generation){chatFilesBusy=false;chatStatus()}}
}
async function chatPacket(p,m){try{return await packet(p,m)}catch(e){if(!p.key||peers.get(p.id)!==p)throw e;return packet(p,m,'relay')}}
async function sendChat(){
 const text=$('chat-input').value.trim(),targets=chatTargets();if(chatSending||!text||!targets.length)return;
 const g=generation,target=chatTarget,id=randomId(),m={id,target,text,own:true,time:Date.now(),recipients:targets.map(p=>p.id),acked:new Set(),failed:false};
 chatSending=true;$('chat-input').value='';$('chat-input').style.height='42px';addChat(m);chatStatus();
 await Promise.all(targets.map(p=>chatPacket(p,{t:'chat',id,text,scope:target==='all'?'all':'direct'}).catch(()=>{m.failed=true})));
 if(g!==generation)return;chatSending=false;chatStatus();renderChat(true);
 setTimeout(()=>{if(g===generation&&m.acked.size<m.recipients.length){m.failed=true;if(chatVisible())renderChat()}},20000)
}
function typingChat(){
 chatStatus();if(!$('chat-input').value.trim()||Date.now()-typingAt<1800)return;typingAt=Date.now();
 const scope=chatTarget==='all'?'all':'direct';for(const p of chatTargets())chatPacket(p,{t:'chat_typing',id:randomId(),scope}).catch(()=>{})
}

const selected=()=>[...selection].map(id=>peers.get(id)).filter(p=>p?.key);
function notice(message){$('notice').textContent=message;$('notice').hidden=false;clearTimeout(noticeTimer);noticeTimer=setTimeout(()=>$('notice').hidden=true,9000)}
let connectedPulseTimer;
function connectedPulse(name){
 const old=$('connected-pulse');if(old)old.remove();clearTimeout(connectedPulseTimer);
 const chip=el('div','✓  Connected · '+name,'connected-pulse');chip.id='connected-pulse';chip.setAttribute('role','status');document.body.append(chip);
 connectedPulseTimer=setTimeout(()=>chip.remove(),1100);
}
function showInbox(){if(!chatVisible())window.DropBridgeLayout?.show('transfers')}
function state(text,on=false){$('state').textContent=text;$('state-dot').classList.toggle('online',on)}
const directReady=p=>p?.dc?.readyState==='open'&&!['closed','failed','disconnected'].includes(p?.pc?.connectionState)&&!['closed','failed','disconnected'].includes(p?.pc?.iceConnectionState);
const defaultNetwork=p=>p?.key?{kind:'relay',label:isNative&&config.lanMode?'LAN relay ready':'Encrypted relay ready',rttMs:null}:{kind:'connecting',label:'Verifying device…',rttMs:null};
function networkOf(p){return directReady(p)?(p.network||{kind:'unknown',label:'Direct • encrypted',rttMs:null}):defaultNetwork(p)}
function updateRoomMode(){
 if(!me||$('room').hidden)return;
 const mode=roomMode([...peers.values()].map(networkOf));
 const label=isNative&&config.lanMode?'Offline LAN room':typeof mode==='string'?mode:'Private room';state(label,true);
}
function renderConnectionBar(){
 const own=$('connection-self-name'),role=$('connection-self-role'),seal=$('connection-seal'),others=$('connection-peers'),bar=others?.closest('.connection-bar');
 if(!bar)return;
 own.textContent=name();role.textContent=host?'You, host':'You';
 // A roster entry is not an authenticated peer. Only display verified keys,
 // and suppress the connected mark while the signaling socket is unavailable.
 const verified=[...peers.values()].filter(p=>p.key&&ws?.readyState===WebSocket.OPEN);
 bar.classList.toggle('has-peers',verified.length>0);
 seal.textContent=verified.length?'Encrypted':rejoining?'Reconnecting…':'Private room';
 others.replaceChildren();
 if(!verified.length){others.append(el('b',rejoining?'Reconnecting to your host':'Waiting for a device'),el('small',rejoining?'Keep this tab open':host?'Share the room invitation':'Waiting for verified connection'))}
 else{
  others.append(el('b',verified.map(p=>p.name).join(', ')));
  others.append(el('small',verified.length===1?(verified[0].rememberedId?'Remembered device':'Verified device'):verified.length+' verified devices'));
 }
 $('devices-panel-title').textContent=host?'Add a device':'Devices';
}
async function inspectNetwork(p){
 if(!p.key||peers.get(p.id)!==p)return;
 if(p.inspecting)return;p.inspecting=true;
 const old=networkOf(p),pc=p.pc,dc=p.dc;
 let n;try{n=directReady(p)?await classifyPeer(pc,dc).catch(()=>({kind:'unknown',label:'Direct • encrypted',rttMs:null})):defaultNetwork(p)}finally{p.inspecting=false}
 if(peers.get(p.id)!==p||pc!==p.pc||dc!==p.dc)return;
 p.network=n;if(old.kind!==n.kind||old.label!==n.label)renderPeers();else updateRoomMode();
}
function routeLabel(p,route){if(route==='relay')return isNative&&config.lanMode?'LAN relay':'Server relay';const n=networkOf(p);return n.kind==='local'?'Local direct':n.kind==='relay'?'TURN relay':n.kind==='direct'?'Online direct':'Direct (route unverified)'}
function name(){
 const ua=navigator.userAgent;
 const fallback=/Android/i.test(ua)?'Android phone':/iPhone/i.test(ua)?'iPhone':/iPad/i.test(ua)?'iPad':/Windows/i.test(ua)?'Windows computer':/Macintosh/i.test(ua)?'Mac computer':/Linux/i.test(ua)?'Linux computer':'My device';
 return $('device').value.trim().slice(0,32)||fallback;
}
function saveDeviceName(){
 const value=name();if(isNative)return nativeCall('name-set',{name:value}).catch(()=>{});
 else try{localStorage.setItem('dropbridge-device-name',value)}catch{}
}
function loadDeviceName(){
 const saved=document.querySelector('meta[name="dropbridge-native-name"]')?.content;
 if(isNative)return saved||name();
 try{return localStorage.getItem('dropbridge-device-name')||name()}catch{return name()}
}
function send(t,to,payload){if(ws?.readyState!==WebSocket.OPEN)throw Error('Room disconnected');ws.send(JSON.stringify({t,to,payload}))}
function bytes(n){return n>=1048576?(n/1048576).toFixed(1)+' MiB':n>=1024?(n/1024).toFixed(1)+' KiB':n+' B'}
function button(text,fn,cls='secondary'){const b=el('button',text,cls);b.onclick=fn;return b}
async function copy(text){try{if(isNative)await nativeCall('copy',{text});else await navigator.clipboard.writeText(text);notice('Copied to clipboard.')}catch{const tmp=el('textarea');tmp.value=text;document.body.appendChild(tmp);tmp.select();try{if(!document.execCommand('copy'))throw Error();notice('Copied to clipboard.')}catch{notice('Clipboard permission unavailable. Select and copy manually.')}tmp.remove()}}
function shortCodeOf(value){const plain=value.trim().toUpperCase().replace(/[ -]/g,'');return /^[0-9A-HJKMNP-TV-Z]{4}$/.test(plain)?plain:null}
function resetShort(){shortGuest=null;shortHosts.clear();clearTimeout(shortExpiry);clearTimeout(shortRequestTimer);shortRequestTimer=null;$('short-pair-generate').disabled=false;$('short-pair-info').textContent='For manual pairing. Verify the device before approving.';$('short-pair-details').hidden=true;$('short-pair-code').textContent='';$('short-pair-pin').textContent='';$('pair-pin').value='';$('pair-pin-row').hidden=true;$('pair-confirm').hidden=true;$('pair-confirm').replaceChildren()}
function requestShortCode(){
 // Never leave the previous (possibly invalidated) code visible while
 // waiting for the server to return the current short invitation.
 const button=$('short-pair-generate');if(button.disabled)return;
 clearTimeout(shortExpiry);$('short-pair-details').hidden=true;
 $('short-pair-code').textContent='';$('short-pair-pin').textContent='';
 $('short-pair-info').textContent='Generating room code and PIN…';button.disabled=true;
 try{
  send('short-create');shortRequestTimer=setTimeout(()=>{button.disabled=false;$('short-pair-info').textContent='No response yet. Generate a new code or use the full invite.'},10000);
 }catch(e){button.disabled=false;$('short-pair-info').textContent='Could not generate code. Try again.';notice(e.message)}
}
function displayShortCode(code,pin,seconds){
 if(!shortCodeOf(code)||!/^\d{4}$/.test(pin))return;
 clearTimeout(shortRequestTimer);shortRequestTimer=null;$('short-pair-generate').disabled=false;
 $('short-pair-code').textContent=code;$('short-pair-pin').textContent=pin;$('short-pair-details').hidden=false;
 $('short-pair-info').textContent='One-time code + PIN · valid for '+seconds+' seconds. Compare verification numbers on both devices.';
 clearTimeout(shortExpiry);shortExpiry=setTimeout(()=>{$('short-pair-details').hidden=true;$('short-pair-info').textContent='Code expired. Generate a new one.'},seconds*1000);
}
function renderGuestVerification(){
 const g=shortGuest;if(!g?.key)return;
 const box=$('pair-confirm');box.hidden=false;box.replaceChildren(el('h2','Verify your connection'),el('p','Compare this number with the host computer. Do not approve if it differs.'),el('p',g.sas,'pair-code'));
 box.append(button(g.confirmed?'Waiting for host…':'Codes match',()=>{g.confirmed=true;renderGuestVerification();finishShortGuest().catch(e=>{clearRoom();notice(e.message)})},'primary'),button('Cancel',clearRoom,'secondary'));
 box.querySelector('.primary').disabled=g.confirmed;
}
async function finishShortGuest(){
 const g=shortGuest;if(!g||!g.confirmed||!g.wrapped||g.finishing)return;
 g.finishing=true;
 const payload=await unpack(g.key,g.room,g.host,g.id,g.wrapped);
 if(!validId(payload.secret)||!validId(payload.nonce)||await roomFromSecret(payload.secret)!==g.room)throw Error('Invalid invite; connection rejected.');
 if(g!==shortGuest)return;
 secret=payload.secret;room=g.room;material=await keyMaterial(secret);identity=await makeIdentity();
 if(g!==shortGuest)return;
 const ready=await pack(g.key,room,g.id,g.host,{nonce:payload.nonce});
 send('short-key',g.host,{ready});
 $('pair-confirm').replaceChildren(el('h2','Verified'),el('p','Waiting for host approval…'));
}
async function handleShortRequest(d){
 const g=generation;if(!d.nearby){$('short-pair-details').hidden=true;clearTimeout(shortExpiry);$('short-pair-info').textContent='Short code used. Compare the verification number below.'}const ctx={id:d.id,name:d.name,pub:d.pub,nearby:d.nearby===true,local:await makeIdentity()};
 const derived=await shortPairKey(ctx.local,d.pub,room,me,d.id,ctx.local.pub,d.pub);
 if(g!==generation)return;Object.assign(ctx,derived);shortHosts.set(d.id,ctx);
 requests.set(d.id,d.name);renderRequests();send('short-key',d.id,{pub:ctx.local.pub});
}
function denyTrusted(id){
 try{send('deny',id)}catch{}
 requests.delete(id);shortHosts.delete(id);pendingTrust.delete(id);renderRequests()
}
async function handleTrustedRequest(d){
 const g=generation;
 try{
  const record=(await loadPairs()).find(x=>x.role==='guest'&&pairAtBase(x)&&x.handle===d.handle&&x.pub===d.devicePub);
  if(g!==generation)return;
  if(!shareHostIdentity||!record||forgottenFileTrust.has(record.id)){denyTrusted(d.id);return}
  const ctx={id:d.id,name:d.name,pub:d.pub,local:await makeIdentity(),trustedRecord:record};
  const derived=await shortPairKey(ctx.local,d.pub,room,me,d.id,ctx.local.pub,d.pub);
  if(g!==generation)return;
  Object.assign(ctx,derived);shortHosts.set(d.id,ctx);requests.set(d.id,d.name);renderRequests();await startTrustCheck(d)
 }catch{if(g===generation)denyTrusted(d.id)}
}
async function approveShort(ctx,remember=false,manual=false){
 if(ctx.sent)return;if(manual){explicitSelection.add(ctx.id);bindExternalPeer(ctx.id)}ctx.remember=remember;ctx.sent=true;ctx.nonce=randomId();renderRequests();
 try{const wrapped=await pack(ctx.key,room,me,ctx.id,{secret,nonce:ctx.nonce});if(shortHosts.get(ctx.id)!==ctx)return;send('short-key',ctx.id,{wrapped})}
 catch(e){ctx.sent=false;renderRequests();notice('Could not approve short connection.')}
}
async function handleShortKey(d){
 if(host){
  const ctx=shortHosts.get(d.from);if(!ctx?.sent||typeof d.payload?.ready!=='string')return;
  try{const ready=await unpack(ctx.key,room,ctx.id,me,d.payload.ready);if(ready.nonce!==ctx.nonce||shortHosts.get(ctx.id)!==ctx)return;
    const trust=pendingTrust.get(ctx.id);
    if(ctx.remember&&trust?.verified){try{if(isNative)await nativeCall('device-remember',{pub:trust.pub,challenge:trust.challenge,signature:trust.signature,name:trust.name});else browserRememberFileDevice(trust.id,trust.name);forgottenFileTrust.delete(trust.id);pausedFileTrust.delete(trust.id);await renderTrustList()}catch{notice('Device approval succeeded, but remembering failed.')}}
    if(shortHosts.get(ctx.id)!==ctx)return;
    if(ctx.trustedRecord){const record=await lookupPair(ctx.trustedRecord.id,'guest');if(shortHosts.get(ctx.id)!==ctx)return;if(!record||record.handle!==ctx.trustedRecord.handle||record.pub!==ctx.trustedRecord.pub||forgottenFileTrust.has(record.id)){denyTrusted(ctx.id);return}}
    send('approve',ctx.id);shortHosts.delete(ctx.id);pendingTrust.delete(ctx.id);requests.delete(ctx.id);renderRequests();if(!ctx.trustedRecord&&!ctx.nearby)requestShortCode()}catch{notice('Short pairing verification failed. Decline and try again.')}
 }else if(shortGuest){
  const g=shortGuest;if(d.from!==g.host)return;
  if(typeof d.payload?.pub==='string'&&!g.key){
   if(g.trustedRecord){
    const c=d.payload.challenge,record=g.trustedRecord;
    if(d.payload.hostPub!==record.pub||!c||c.room!==g.room||c.guest!==g.id||c.host!==g.host||c.pair!==d.payload.pub||!validId(c.nonce)){clearRoom();notice('Remembered host identity did not match.');return}
    const checked=await verifyDevice(record.pub,c,d.payload.signature);
    if(g!==shortGuest)return;
    if(!checked.valid||checked.id!==record.id){clearRoom();notice('Remembered host signature did not match.');return}
    g.confirmed=true;
   }
   const derived=await shortPairKey(g.local,d.payload.pub,g.room,g.host,g.id,d.payload.pub,g.local.pub);
   if(g!==shortGuest)return;Object.assign(g,derived);if(g.trustedRecord){$('waiting-title').textContent='Remembered host verified';$('waiting-detail').textContent='Confirming private session…'}else renderGuestVerification()
  }else if(typeof d.payload?.wrapped==='string'&&g.key){g.wrapped=d.payload.wrapped;await finishShortGuest()}
 }
}
async function getDeviceIdentity(){
 if(!isNative)return browserDevice();
 const info=await nativeCall('device-info');
 return {...info,sign:async challenge=>(await nativeCall('device-sign',{challenge})).signature};
}
function validPub(pub){return typeof pub==='string'&&/^[A-Za-z0-9_-]{87}$/.test(pub)}
async function loadPairs(){return isNative?(await nativeCall('device-pairs')).pairs:browserPairTrust()}
async function savePair(proof,name,handle,role,base=nativeBase){
 if(!proof||!validHandle(handle))throw Error('Device pair proof missing');
 if(isNative)return nativeCall('device-pair-remember',{pub:proof.pub,challenge:proof.challenge,signature:proof.signature,name,handle,role,base});
 return browserRememberPair(proof.pub,proof.challenge,proof.signature,name,handle,role,base)
}
function pairAtBase(pair){return pair.base===nativeBase}
async function lookupPair(id,role){return (await loadPairs()).find(d=>d.id===id&&d.role===role&&pairAtBase(d))}
async function registerPairs(){
 if(!host||!me||ws?.readyState!==WebSocket.OPEN)return;
 const g=generation,epoch=++trustedRegisterEpoch;
 const pairs=shareHostIdentity?(await loadPairs()).filter(d=>d.role==='guest'&&pairAtBase(d)&&!forgottenFileTrust.has(d.id)&&validHandle(d.handle)&&validPub(d.pub)).slice(0,100).map(d=>({id:d.id,handle:d.handle,guestPub:d.pub})):[];
 if(g===generation&&epoch===trustedRegisterEpoch&&host&&me){registeredPairs=pairs;send('trusted-register',undefined,{pairs:pairs.map(({handle,guestPub})=>({handle,guestPub}))})}
}
function scheduleRegisterPairs(){clearTimeout(trustedRegisterTimer);trustedRegisterTimer=setTimeout(()=>registerPairs().catch(()=>{}),250)}
function randomHandle(){return Array.from(crypto.getRandomValues(new Uint8Array(32)),b=>b.toString(16).padStart(2,'0')).join('')}
async function guestPairGrant(p,handle){
 if(host||!p.host||!joinIdentity||!validHandle(handle)||peers.get(p.id)!==p)return;
 const proof=p.verifiedFileIdentity;
 if(!proof){p.pendingPairHandle=handle;return}
 p.pendingPairHandle=null;if(forgottenFileTrust.has(proof.id))return;
 const g=generation;
 await savePair(proof,p.name,handle,'host');
 if(g!==generation||peers.get(p.id)!==p)return;
 p.rememberedId=proof.id;p.autoAccept=!pausedFileTrust.has(proof.id);renderPeers();await renderTrustList();
 notice('Host remembered. Next time choose '+p.name+' and enter its current PIN.')
}
async function grantPair(p){
 const proof=p.verifiedFileIdentity;
 if(!host||!shareHostIdentity||!proof||p.rememberedId!==proof.id||forgottenFileTrust.has(proof.id)||peers.get(p.id)!==p||p.pairGrantBusy)return;
 const g=generation;p.pairGrantBusy=true;
 try{
  let record=await lookupPair(proof.id,'guest');
  if(g!==generation||peers.get(p.id)!==p||forgottenFileTrust.has(proof.id))return;
  if(!record)record=await savePair(proof,p.name,randomHandle(),'guest');
  if(g!==generation||peers.get(p.id)!==p||forgottenFileTrust.has(proof.id))return;
  if(record.pub!==proof.pub)throw Error('Remembered key changed');
  await registerPairs();
  await packet(p,{t:'trusted-pair',id:randomId(),handle:record.handle},'relay')
 }finally{p.pairGrantBusy=false}
}
async function chooseTrustedHost(record){
 if(!$('room').hidden||!$('waiting').hidden)return;
 if(!record||record.role!=='host'||!validHandle(record.handle)||!validPub(record.pub))return;
 if(!pairAtBase(record)){
  if(!isNative){notice('This host was remembered on another network. Open the correct DropBridge server or scan a new invitation.');return}
  try{
   const u=new URL(record.base),online=u.origin===PUBLIC_BASE;
   if(u.origin!==record.base||(!online&&(u.protocol!=='http:'||u.port!=='8766')))throw Error('Invalid remembered network');
   await pairPrefsPending;await saveDeviceName();await nativeCall('mode-set',{mode:online?'online':'join',address:online?null:u.hostname});
   try{sessionStorage.setItem('dropbridge-selected-host',record.id)}catch{}
   location.replace('/');return
  }catch{notice('Could not reach the remembered network. Scan a current invitation.');return}
 }
 selectedTrustedHost=record;
 $('trusted-host-selected').textContent=record.name;$('trusted-pin').value='';$('trusted-pin-form').hidden=false;$('invite-banner').hidden=true;$('trusted-pin').focus();
}
async function renderTrustedHosts(){
 const panel=$('trusted-host-panel'),list=$('trusted-host-list');if(!panel||!list)return;
 try{
  const pairs=(await loadPairs()).filter(d=>d.role==='host');list.replaceChildren();panel.hidden=!pairs.length;
  for(const d of pairs){
   const row=el('div',undefined,'file-row');
   const choose=button(d.name+' · Join with PIN',()=>chooseTrustedHost(d),'secondary');
   row.append(choose,button('Forget',()=>forgetDevice(d.id).catch(()=>notice('Could not forget host.')),'linkbtn'));list.append(row);
  }
  if(selectedTrustedHost&&!pairs.some(d=>d.id===selectedTrustedHost.id&&d.base===selectedTrustedHost.base&&d.handle===selectedTrustedHost.handle)){selectedTrustedHost=null;$('trusted-pin-form').hidden=true}
  try{const id=sessionStorage.getItem('dropbridge-selected-host');if(id){sessionStorage.removeItem('dropbridge-selected-host');const record=pairs.find(d=>d.id===id&&pairAtBase(d));if(record)chooseTrustedHost(record)}}catch{}
 }catch{panel.hidden=true}
}
async function startTrustedJoin(){
 if(!$('room').hidden||!$('waiting').hidden)return;
 const record=selectedTrustedHost,pin=$('trusted-pin').value.trim();
 if(!record||!/^\d{4}$/.test(pin)){notice('Enter the Trusted device PIN shown by the remembered host.');return}
 if(!isSecureContext||!crypto.subtle){notice('Use the Windows or Android app for offline LAN.');return}
 const current=await lookupPair(record.id,'host').catch(()=>null);
 if(!$('room').hidden||!$('waiting').hidden)return;
 if(!current||current.handle!==record.handle||current.pub!==record.pub){notice('This remembered host is no longer trusted. Use a new invitation.');return}
 clearRoom();const g=generation;
 try{
  await Promise.race([configReady,sleep(3000)]);if(g!==generation)return;
  const local=await makeIdentity(),device=await getDeviceIdentity();
  if(g!==generation)return;
  joinIdentity=device;shortGuest={local,trustedRecord:current};
  $('setup').hidden=true;$('waiting').hidden=false;state('Verifying remembered host…');$('waiting-title').textContent='Joining '+current.name+'…';$('waiting-detail').textContent='Checking the remembered identities and current PIN.';
  attachSocket(g,{t:'join-trusted',v:4,handle:current.handle,pin,pub:local.pub,name:name(),resume:true},()=>{
   if(resumeSession&&suspendForResume())return;
   const last=!$('notice').hidden?$('notice').textContent:'';
   clearRoom();if(!last)notice('Could not reconnect to the remembered host. Try its current PIN or use a new invitation.')
  },()=>notice('Could not connect to the remembered host.'));
 }catch(e){if(g===generation){clearRoom();notice(e.message)}}
}
async function answerTrustedPreflight(d){
 const g=shortGuest,c=d.challenge,device=joinIdentity,epoch=generation;
 if(!g?.trustedRecord||!device||!c||c.room!==g.trustedRecord.handle||!peerIdValid(c.guest)||!peerIdValid(c.host)||c.guest===c.host||!validId(c.nonce)||c.pair!==g.local.pub){clearRoom();notice('Invalid remembered-host challenge.');return}
 const signature=await device.sign(c);
 if(epoch===generation&&g===shortGuest&&ws?.readyState===WebSocket.OPEN)ws.send(JSON.stringify({t:'trusted-auth',signature}))
}

async function renderTrustList(){
 renderTrustedHosts().catch(()=>{});
 try{
  const devices=isNative?(await nativeCall('device-list')).devices:browserFileTrust();
  if(!isNative&&$('native-room-trust'))$('native-room-trust').hidden=!devices.length;
  if($('web-trust-home-panel'))$('web-trust-home-panel').hidden=isNative||!devices.length;
  for(const id of ['native-trust-home','native-trust-room','web-trust-home']){
   const list=$(id);if(!list)continue;list.replaceChildren();
   if(!devices.length)list.append(el('small','No remembered devices yet.'));
   for(const d of devices){
    const row=el('div',undefined,'file-row');const name=el('span',d.name+' · '+d.id.slice(0,12));name.title=d.id;
    row.append(name,button('Forget',()=>forgetDevice(d.id).catch(()=>notice('Could not forget device. Try again.')),'linkbtn'));list.append(row);
   }
  }
 }catch{}
}
function approveRequest(id,manual=false){
 if(!requests.has(id))return;if(manual){explicitSelection.add(id);bindExternalPeer(id)}
 send('approve',id);requests.delete(id);pendingTrust.delete(id);renderRequests();
}
async function startTrustCheck(d){
 if(!validPub(d.devicePub))return;
 const challenge={room,host:me,guest:d.id,nonce:randomId(),...(d.short?{pair:d.pub}:{})};
 pendingTrust.set(d.id,{pub:d.devicePub,challenge,name:d.name});
 renderRequests();send('trust-challenge',d.id,challenge);
}
async function onTrustChallenge(d){
 const c=d.payload;
 if(!joinIdentity||!pendingGuestId||c?.room!==(room||shortGuest?.room)||c?.guest!==pendingGuestId||c?.host!==d.from||!validId(c?.nonce)|| (shortGuest ? c.pair!==shortGuest.local.pub : !!c.pair))return;
 const g=generation;
 const signature=await joinIdentity.sign(c);
 if(g===generation&&pendingGuestId===c.guest)send('trust-proof',d.from,{challenge:c,signature});
}
async function onTrustProof(d){
 const ctx=pendingTrust.get(d.from),proof=d.payload,g=generation;
 if(!ctx||!requests.has(d.from)||!proof?.challenge||Object.keys(ctx.challenge).some(k=>ctx.challenge[k]!==proof.challenge[k]))return;
 try{
  const result=isNative?await nativeCall('device-check',{pub:ctx.pub,challenge:ctx.challenge,signature:proof.signature}):await verifyDevice(ctx.pub,ctx.challenge,proof.signature);
  if(g!==generation||pendingTrust.get(d.from)!==ctx||!requests.has(d.from))return;
  if(!result.valid){if(shortHosts.get(d.from)?.trustedRecord)denyTrusted(d.from);else{ctx.invalid=true;renderRequests()}return}
  ctx.verified=true;ctx.signature=proof.signature;ctx.id=result.id;ctx.trusted=result.trusted;
  const short=shortHosts.get(d.from);
  if(short?.trustedRecord){
   const record=await lookupPair(result.id,'guest');
   if(g!==generation||pendingTrust.get(d.from)!==ctx||shortHosts.get(d.from)!==short)return;
   if(!result.valid||!result.trusted||!shareHostIdentity||!record||record.handle!==short.trustedRecord.handle||record.pub!==ctx.pub||ctx.challenge.pair!==short.pub||forgottenFileTrust.has(result.id)){denyTrusted(d.from);return}
   const hostIdentity=await getDeviceIdentity(),challenge={room,guest:d.from,host:me,nonce:randomId(),pair:short.local.pub};
   const signature=await hostIdentity.sign(challenge);
   if(g!==generation||shortHosts.get(d.from)!==short||forgottenFileTrust.has(result.id))return;
   send('short-key',d.from,{pub:short.local.pub,hostPub:hostIdentity.pub,challenge,signature});
   short.trustedVerified=true;if(allowRememberedAuto&&!externalFlow){await approveShort(short);notice('Remembered device verified: '+ctx.name)}else renderRequests();return
  }
  if(result.trusted&&allowRememberedAuto&&!externalFlow){
   if(short){
    // The verified device signature includes the exact guest ephemeral key.
    // Therefore the wrapped invitation is encrypted only to the remembered
    // device, not a substituted short-pair key. Guest still confirms SAS.
    if(ctx.challenge.pair!==short.pub)throw Error('Short key mismatch');
    await approveShort(short);renderRequests();notice('Remembered device verified. Guest must still match the pairing number.');
   }else{approveRequest(d.from);notice('Remembered device connected: '+ctx.name)}
  }else renderRequests();
 }catch{if(shortHosts.get(d.from)?.trustedRecord)denyTrusted(d.from);else{ctx.invalid=true;renderRequests()}}
}
async function rememberAndApprove(id){
 const ctx=pendingTrust.get(id),g=generation;
 if(!ctx?.verified||!requests.has(id))return;
 try{
  if(isNative)await nativeCall('device-remember',{pub:ctx.pub,challenge:ctx.challenge,signature:ctx.signature,name:ctx.name});else browserRememberFileDevice(ctx.id,ctx.name);
  forgottenFileTrust.delete(ctx.id);pausedFileTrust.delete(ctx.id);
  if(g===generation&&pendingTrust.get(id)===ctx){approveRequest(id,true);await renderTrustList();notice('Device remembered. Verified joins and file acceptance can be automatic; revoke anytime.')}
 }catch{notice('Could not remember device. You can approve it once.')}
}
// A remembered join alone does not grant automatic file acceptance. Bind
// the persistent-device proof to the fresh authenticated peer ECDH key in
// the current room. A same-name device or copied invite cannot inherit trust.
async function requestFileTrust(p){
 if((!host&&!p.host)||!p.key||!validPub(p.remotePub)||peers.get(p.id)!==p)return;
 const challenge={room,host:me,guest:p.id,nonce:randomId(),pair:p.remotePub};
 p.fileTrustChallenge=challenge;
 await packet(p,{t:'file-trust-challenge',id:randomId(),challenge},'relay');
}
async function answerFileTrust(p,m){
 const c=m.challenge;
 if(!c||c.room!==room||c.host!==p.id||c.guest!==me||c.pair!==identity?.pub||!validId(c.nonce))return;
 const g=generation;
 const device=host&&shareHostIdentity?await getDeviceIdentity():!host&&p.host?joinIdentity:null;
 if(!device||g!==generation||peers.get(p.id)!==p)return;
 const signature=await device.sign(c);
 if(g===generation&&peers.get(p.id)===p)
  await packet(p,{t:'file-trust-proof',id:randomId(),challenge:c,pub:device.pub,signature},'relay');
}
async function verifyFileTrust(p,m){
 const c=p.fileTrustChallenge,g=generation;
 if(!c||!m.challenge||Object.keys(c).some(k=>c[k]!==m.challenge[k])||!validPub(m.pub))return;
 p.fileTrustChallenge=null;
 const result=isNative?await nativeCall('device-check',{pub:m.pub,challenge:c,signature:m.signature}):await verifyDevice(m.pub,c,m.signature);
 if(g!==generation||peers.get(p.id)!==p||p.remotePub!==c.pair||!result.valid)return;
 p.verifiedFileIdentity={id:result.id,pub:m.pub,challenge:c,signature:m.signature};
 if(!host&&p.pendingPairHandle)await guestPairGrant(p,p.pendingPairHandle).catch(()=>{});
 if(result.trusted&&!forgottenFileTrust.has(result.id)){p.rememberedId=result.id;p.autoAccept=!pausedFileTrust.has(result.id)}
 renderPeers();
 if(host&&p.rememberedId)grantPair(p).catch(()=>{});
 if(p.rememberedId&&p.autoAccept&&uiPrefs.autoFiles&&uiPrefs.mode!=='clipboard'){
  // A received offer may precede completion of the identity check. Do not
  // auto-accept anything already declined/accepted, oversized or needing a
  // user-selected disk path.
  for(const x of incoming.values()){
   if(peers.get(p.id)!==p||!p.autoAccept||!uiPrefs.autoFiles||uiPrefs.mode==='clipboard')break;
   if(x.peer===p.id&&!x.chatFile&&!x.directShare&&!x.accepted&&!x.accepting&&!x.done&&receivedBytes+x.size<=MAX_MEMORY){
    x.set('Automatically accepted from remembered device');await acceptFile(p,x,false,false);
   }
  }
 }
}
async function rememberFilePeer(p){
 const proof=p.verifiedFileIdentity,g=generation;
 if(!proof||!p.key||peers.get(p.id)!==p)return;
 if(isNative){await nativeCall('device-remember',{pub:proof.pub,challenge:proof.challenge,signature:proof.signature,name:p.name})}
 else browserRememberFileDevice(proof.id,p.name);
 if(g!==generation||peers.get(p.id)!==p)return;
 p.rememberedId=proof.id;forgottenFileTrust.delete(proof.id);allowPeerFiles(p);await renderTrustList();if(host)await grantPair(p).catch(()=>{});
}
function pausePeerFiles(p){
 p.autoAccept=false;if(p.rememberedId)pausedFileTrust.add(p.rememberedId);
 renderPeers();notice('Auto-accept turned off for '+p.name+' in this room')
}
function allowPeerFiles(p){
 if(!uiPrefs.autoFiles){notice('Enable Auto accept file transfer in Settings first.');return}
 if(p.rememberedId)pausedFileTrust.delete(p.rememberedId);
 p.autoAccept=true;renderPeers();notice('Automatically accepting files from '+p.name+' while memory is available.')
}
async function forgetDevice(id){
 pausedFileTrust.add(id);forgottenFileTrust.add(id);trustedRegisterEpoch++;
 // Forgetting the current host must not silently re-grant trust after a
 // same-tab reload/resume using the earlier room consent.
 if(!host&&[...peers.values()].some(p=>p.host&&(p.rememberedId===id||p.verifiedFileIdentity?.id===id))){
  joinIdentity=null;
  if(resumeSession){resumeSession.remember=false;try{sessionStorage.setItem(RESUME_STORAGE,JSON.stringify(resumeSession))}catch{}}
 }

 if(host&&me&&ws?.readyState===WebSocket.OPEN){registeredPairs=registeredPairs.filter(p=>p.id!==id);send('trusted-register',undefined,{pairs:registeredPairs.map(({handle,guestPub})=>({handle,guestPub}))})}
 if(isNative)await nativeCall('device-pair-forget',{id});else await browserForgetPair(id);await registerPairs().catch(()=>{});
 for(const p of peers.values())if(p.rememberedId===id){p.rememberedId=null;p.autoAccept=false}
 renderPeers();await renderTrustList();notice(isNative?'Device forgotten. Future automatic file acceptance and remembered joins are disabled.':'Device forgotten. Future automatic file acceptance is disabled.')
}
function inviteLink(){return nativeBase+'/#join='+secret}
function invitation(value){const s=value.trim();if(/^[A-Za-z0-9_-]{22}$/.test(s))return s;try{const u=new URL(s);if(u.origin===nativeBase&&u.hash.startsWith('#join='))return u.hash.slice(6)}catch{}throw Error('Paste the complete invitation code or this website’s invite link.')}
function renderInvite(){const q=$('qr');q.replaceChildren();
 if(nativeMode==='host'||nativeMode==='join'){
  q.hidden=false;$('copy-invite').textContent='Copy offline LAN invite';$('invite-instructions').textContent='Scan this QR with the DropBridge Android app, or on another Windows PC choose Join offline LAN and enter '+new URL(nativeBase).hostname+'. Ordinary phone browsers need secure online mode.';
 }else{
 q.hidden=false;$('copy-invite').textContent='Copy invite link';$('invite-instructions').textContent='Scan with the DropBridge app or your phone camera, open the invitation, then tap Join.';}
if(typeof qrcode!=='function'){q.textContent='QR unavailable — copy invite';return}const qr=qrcode(0,'M');qr.addData(inviteLink());qr.make();const img=el('img');img.src=qr.createDataURL(4,4);img.alt='Scan this private invitation';q.append(img)}
function socketURL(){return (location.protocol==='https:'?'wss:':'ws:')+'//'+location.host+'/ws'+(isNative?'?native='+encodeURIComponent(nativeToken):'')}
function persistResume(d){
 if(!validId(secret)||!peerIdValid(d.id)||!resumeTokenValid(d.resumeToken))return;
 resumeSession={base:nativeBase,room,secret,peer:d.id,token:d.resumeToken,remember:!!joinIdentity,grace:Math.min(300,Math.max(1,Number(d.resumeGrace)||300))};
 try{sessionStorage.setItem(RESUME_STORAGE,JSON.stringify(resumeSession))}catch{}
}
function forgetResume(){
 resumeSession=null;rejoining=false;clearTimeout(resumeTimer);clearTimeout(resumeWatchdog);clearTimeout(pingTimer);
 resumeTimer=resumeWatchdog=pingTimer=null;
 try{sessionStorage.removeItem(RESUME_STORAGE)}catch{}
}
function cancelReservedSession(record){
 // Best effort while connectivity is available. If offline, the server
 // expires the reservation soon; this tab still discards the credential.
 if(!record||navigator.onLine===false)return;
 try{
  const socket=new WebSocket(socketURL()),timer=setTimeout(()=>socket.close(),5000);
  socket.onopen=()=>socket.send(JSON.stringify({t:'resume-cancel',v:4,room:record.room,peer:record.peer,token:record.token}));
  socket.onclose=()=>clearTimeout(timer);socket.onerror=()=>socket.close();
 }catch{}
}
function clearRoom(revoke=true){
 const wasInRoom=!$('room').hidden;
 startNearbyVisible=false; if(isNative&&host&&nativeMode==='host')nativeCall('nearby-visible',{visible:false}).catch(()=>{});
 $('nearby-visible').checked=false;$('nearby-visible-row').hidden=true;$('nearby-visible-status').hidden=true;
 if(rejoining&&revoke!==false)cancelReservedSession(resumeSession);
 forgetResume();awayGuests=[];registeredPairs=[];trustedRegisterEpoch++;
 if($('trusted-room-pin-panel')){$('trusted-room-pin-panel').hidden=true;$('trusted-room-pin').textContent=''}clearTimeout(trustedRegisterTimer);trustedRegisterTimer=null;
 if($('trusted-pin'))$('trusted-pin').value='';
 $('invite-banner').hidden=true;
 generation++; if(isNative)resetNativeSync(); for(const p of peers.values())closeRTC(p)
 for(const x of outgoing.values()){x.cancelled=true;x.wake?.(false);x.resumeWake?.(null)}for(const x of incoming.values())finishIncoming(x,'Room ended');for(const u of urls)URL.revokeObjectURL(u);
 peers.clear();historySeen.clear();selection.clear();explicitSelection.clear();cancelExternalFlow();requests.clear();pendingTrust.clear();pausedFileTrust.clear();forgottenFileTrust.clear();joinIdentity=null;pendingGuestId=null;$('waiting-device-id').textContent='';incoming.clear();outgoing.clear();urls.clear();seen.clear();completedIncoming.clear();receivedBytes=0;files=[];
 secret=room=me=identity=material=localProof=null;host=false;textSending=false;filesSending=false;if($('settings-dialog').open)$('settings-dialog').close();$('file-batch-status').hidden=true;resetChat();resetShort();
 if(ws){ws.onclose=null;if(ws.readyState===WebSocket.OPEN)try{ws.send(JSON.stringify({t:'leave'}))}catch{}ws.close();ws=null}
 document.body.classList.remove('in-room');$('inbox-jump').hidden=true;$('room').hidden=true;$('waiting').hidden=true;$('setup').hidden=false;$('transfers').replaceChildren();refreshBulkDownload();$('empty').hidden=false;$('text').value='';$('selected-files').replaceChildren();$('files').value='';$('code').value='';$('qr').replaceChildren();$('phrase').textContent='';$('phrase').hidden=true;$('show-code').textContent='Show full invite code';state('Not connected');
 if(wasInRoom&&isNative&&pendingConnection()){
  $('create').disabled=true;$('join').disabled=true;
  setTimeout(()=>applyPendingNativeConnection().catch(e=>{ $('create').disabled=false;$('join').disabled=false;notice(e.message)}),800);
 }
}
function attachSocket(g,first,onClose,onError){
 const socket=new WebSocket(socketURL());ws=socket;socket.binaryType='arraybuffer';wsQueue=Promise.resolve();
 let queuedFrames=0,queuedBytes=0;
 socket.onopen=()=>{if(g===generation&&ws===socket)socket.send(JSON.stringify(first))};
 socket.onmessage=e=>{
  if(g!==generation||ws!==socket)return;
  const size=typeof e.data==='string'?e.data.length*2:e.data.byteLength;
  if(++queuedFrames>1024||(queuedBytes+=size)>48*1024*1024){
   notice('Connection input limit reached. Reconnect before retrying.');socket.close(4009,'Input limit');return;
  }
  wsQueue=wsQueue.then(async()=>{if(g===generation&&ws===socket){
   if(typeof e.data==='string')await handleServer(JSON.parse(e.data));
   else{const frame=new Uint8Array(e.data),from=new TextDecoder().decode(frame.subarray(0,24)),p=peers.get(from);if(p?.key)queueChunk(p,frame.subarray(24),'relay')}
  }}).catch(err=>{if(g===generation&&ws===socket)notice(err.message||'Connection error')}).finally(()=>{queuedFrames--;queuedBytes-=size});
 };
 socket.onerror=()=>{if(g===generation&&ws===socket&&onError)onError()};
 socket.onclose=()=>{
  // Consume a queued welcome/ended frame before deciding whether to resume.
  const queue=wsQueue;queue.finally(()=>{if(g===generation&&ws===socket)onClose()});
 };
 return socket;
}
function detachSocket(){
 if(ws){const old=ws;ws=null;old.onopen=old.onmessage=old.onerror=old.onclose=null;try{old.close()}catch{}}
}
function leaveResume(reason){forgetResume();clearRoom(false);notice(reason)}
function scheduleResume(delay){
 clearTimeout(resumeTimer);resumeTimer=null;
 if(!rejoining||!resumeSession)return;
 if(Date.now()>=resumeDeadline){leaveResume('Reconnection expired. Ask the host for a new invitation.');return}
 resumeTimer=setTimeout(attemptResume,delay);
}
async function attemptResume(){
 resumeTimer=null;
 if(!rejoining||!resumeSession)return;
 if(Date.now()>=resumeDeadline){leaveResume('Reconnection expired. Ask the host for a new invitation.');return}
 if(navigator.onLine===false){scheduleResume(5000);return}
 const record=resumeSession,g=++generation;
 detachSocket();clearTimeout(resumeWatchdog);
 try{
  identity=await makeIdentity();localProof=null;
  if(g!==generation||!rejoining||resumeSession!==record)return;
  resumeAttempts++;
  const again=()=>{
   if(g!==generation||!rejoining)return;
   clearTimeout(resumeWatchdog);detachSocket();
   scheduleResume(Math.min(15000,1000*2**Math.min(resumeAttempts-1,4)));
  };
  attachSocket(g,{t:'resume',v:4,room:record.room,peer:record.peer,token:record.token},()=>{if(rejoining)again();else suspendForResume()});
  resumeWatchdog=setTimeout(again,25000);
 }catch{if(g===generation&&rejoining)scheduleResume(3000)}
}
function suspendForResume(){
 if(!resumeSession||host)return false;
 if(rejoining)return true;
 rejoining=true;resumeDeadline=Date.now()+resumeSession.grace*1000;resumeAttempts=0;
 generation++;detachSocket();clearTimeout(pingTimer);pingTimer=null;
 if(isNative)resetNativeSync();
 for(const p of peers.values())closeRTC(p);
 for(const x of outgoing.values()){
  x.cancelled=true;x.cancelReason='Connection interrupted; send again after reconnecting.';x.set(x.cancelReason);x.done=true;x.card.dataset.done='1';x.actions.replaceChildren();x.wake?.(false);x.resumeWake?.(null);
 }
 for(const x of incoming.values())finishIncoming(x,'Connection interrupted; ask sender to resend.');
 outgoing.clear();incoming.clear();completedIncoming.clear();peers.clear();selection.clear();explicitSelection.clear();cancelExternalFlow();requests.clear();pendingTrust.clear();awayGuests=[];
 for(const m of chatHistory)if(m.own&&m.acked.size<m.recipients.length)m.failed=true;
 chatSending=false;chatFilesBusy=false;chatSelectionExplicit=false;chatExplicitPeers.clear();clearChatDraft();textSending=false;filesSending=false;$('file-batch-status').hidden=true;me=identity=localProof=null;
 renderRequests();renderPeers();if(chatVisible())renderChat();
 state('Reconnecting…');setText($('room-title'),'Reconnecting…');setText($('room-description'),'Returning to the approved room. Keep this tab open.');
 scheduleResume(0);return true;
}
function checkGuestConnection(){
 if(document.hidden)return;
 if(rejoining&&resumeSession){if(resumeTimer!==null)scheduleResume(0);return}
 if(!resumeSession||host||!me)return;
 if(ws?.readyState!==WebSocket.OPEN){suspendForResume();return}
 clearTimeout(pingTimer);
 const socket=ws;
 try{send('ping');pingTimer=setTimeout(()=>{if(ws===socket&&resumeSession&&!host)suspendForResume()},10000)}
 catch{suspendForResume()}
}
async function restoreGuestSession(){
 if(!$('invite-banner').hidden||location.hash.startsWith('#join=')){
  try{sessionStorage.removeItem(RESUME_STORAGE)}catch{};return;
 }
 let record;
 try{record=JSON.parse(sessionStorage.getItem(RESUME_STORAGE)||'null')}catch{}
 if(!record||record.base!==nativeBase||!validId(record.secret)||!peerIdValid(record.peer)||!resumeTokenValid(record.token)||!Number.isFinite(record.grace)||record.grace<1||record.grace>300){
  try{sessionStorage.removeItem(RESUME_STORAGE)}catch{};return;
 }
 const g=++generation;
 resumeSession=record;rejoining=true;resumeDeadline=Date.now()+record.grace*1000;resumeAttempts=0;
 $('setup').hidden=true;$('waiting').hidden=false;$('waiting-title').textContent='Reconnecting…';$('waiting-detail').textContent='Returning to your approved room.';state('Reconnecting…');
 try{
  const restoredRoom=await roomFromSecret(record.secret);
  if(g!==generation)return;
  if(restoredRoom!==record.room)throw Error('Room session invalid.');
  const restoredMaterial=await keyMaterial(record.secret);
  if(g!==generation)return;
  room=restoredRoom;secret=record.secret;material=restoredMaterial;
  const device=record.remember?await getDeviceIdentity().catch(()=>null):null;
  if(g!==generation)return;
  joinIdentity=device;
  scheduleResume(0);
 }catch{if(g===generation)leaveResume('Unable to restore the room. Join again.')}
}
async function setup(create,nearbyJoinTicket=null,directShareIds=null){
 const advertiseOnWelcome=create&&startNearbyVisible;
 if(!isSecureContext||!crypto.subtle){notice('HTTPS is required for private pairing.');return}
 const oldCode=$('code').value;saveDeviceName();shareHostIdentity=create&&($('host-file-identity')?.checked??isNative);
 if(!create&&nativeMode){
  try{
   const u=new URL(oldCode.trim());
   if(u.origin!==nativeBase&&u.hash.startsWith('#join=')&&validId(u.hash.slice(6))){
    const online=u.origin===PUBLIC_BASE;
    if(online||u.protocol==='http:'&&u.port==='8766'&&!u.username&&!u.password){
     $('native-mode-reason').textContent='Switching to the invitation network…';
     try{await pairPrefsPending;await saveDeviceName();await nativeCall('mode-set',{mode:online?'online':'join',address:online?null:u.hostname});location.replace('/'+u.hash);return}catch(e){notice(e.message);return}
    }
   }
  }catch{}
 }
 const nearby=!!(!create&&isNative&&nativeMode==='join'&&nearbyTicket(nearbyJoinTicket));const short=!create&&!nearby?shortCodeOf(oldCode):null,pin=$('pair-pin').value.trim(),rememberJoin=$('remember-join').checked;allowRememberedAuto=isNative?$('trust-auto').checked:$('web-trust-auto').checked;if(short&&!/^\d{4}$/.test(pin)){$('pair-pin-row').hidden=false;$('pair-pin').focus();notice('Enter the 4-digit PIN from the host.');return}clearRoom();if(create&&directShareIds?.length){externalFlow={ids:directShareIds.slice(),peerId:null,awaitApproval:true};renderExternalFiles()}startNearbyVisible=advertiseOnWelcome;const g=generation;
 try{
  await Promise.race([configReady,sleep(3000)]);if(g!==generation)return;if(short||nearby){shortGuest={local:await makeIdentity(),nearby}}else{secret=create?randomId():invitation(oldCode);room=await roomFromSecret(secret);material=await keyMaterial(secret);identity=await makeIdentity()}
  if(!create&&rememberJoin){
   try{const device=await getDeviceIdentity();if(g!==generation)return;joinIdentity=device;$('waiting-device-id').textContent='Your device ID: '+device.id.slice(0,12);$('waiting-device-id').title=device.id}catch{if(g===generation)notice('Device ID unavailable; ask host to approve once.')}
  }
  if(g!==generation)return;
  $('setup').hidden=true;$('waiting').hidden=false;state(create?'Creating room…':'Connecting…');$('waiting-title').textContent=create?'Creating room…':'Connecting to host…';$('waiting-detail').textContent=config.lanMode?'Connecting on your private network.':'The free online service may take a minute to wake. Keep this screen open.';
  attachSocket(g,nearby?{t:'join-nearby',ticket:nearbyJoinTicket,pub:shortGuest.local.pub,name:name(),v:4,resume:true,...(joinIdentity?{devicePub:joinIdentity.pub}:{})}:short?{t:'join-short',code:short,pin,pub:shortGuest.local.pub,name:name(),v:4,resume:true,...(joinIdentity?{devicePub:joinIdentity.pub}:{})}:{t:create?'create':'join',room,name:name(),v:4,...(!create?{resume:true}:{}),...(joinIdentity?{devicePub:joinIdentity.pub}:{})},()=>{
   if(!create&&resumeSession&&suspendForResume())return;
   const retry=!create&&!me;const last=!$('notice').hidden?$('notice').textContent:'';clearRoom();if(retry){$('code').value=oldCode;if(validId(oldCode))$('invite-banner').hidden=false;else if(short){$('pair-pin-row').hidden=false;$('pair-pin').value=pin}}notice(last||'Room disconnected. Create or join again.')
  },()=>notice('Unable to connect to the server.'));
 }catch(e){clearRoom();notice(e.message)}
}
function peer(id){let p=peers.get(id);if(!p){p={id,name:'Device',queue:Promise.resolve(),signalQueue:[],connected:false,autoAccept:false,maxReceive:MAX_MEMORY,epoch:0,pendingCandidates:new Map(),rtcRetries:0};peers.set(id,p)}return p}
async function announce(p){if(p.announced||!me||!identity)return;p.announced=true;localProof??=await proof(material.hmac,room,me,identity.pub);send('key',p.id,{pub:identity.pub,proof:localProof,maxReceive:MAX_RECEIVE,rtc:!!window.RTCPeerConnection})}
async function handleServer(d){
 switch(d.t){
 case 'welcome':{
  const wasRejoining=rejoining;
  if(!d.host&&resumeTokenValid(d.resumeToken))persistResume(d);
  if(!configLoaded){const g=generation;await loadConfig(4000);if(g!==generation||ws?.readyState!==WebSocket.OPEN)return}
  if(wasRejoining){rejoining=false;clearTimeout(resumeTimer);clearTimeout(resumeWatchdog);resumeTimer=resumeWatchdog=null}
  setText($('room-title'),'Private room');setText($('room-description'),'Send files, links and text between your devices');
  me=d.id;host=d.host;if(shortGuest){if(!secret||!material||!identity){clearRoom();notice('Pairing was not verified.');return}shortGuest=null;$('pair-confirm').hidden=true;$('pair-confirm').replaceChildren()}$('setup').hidden=true;$('waiting').hidden=true;$('room').hidden=false;document.body.classList.add('in-room');$('inbox-jump').hidden=false;$('invite').hidden=!host;state('Private room',true);if(host){renderInvite();setQR(true);if(externalFlow?.awaitApproval)requestAnimationFrame(()=>{if(host&&me&&externalFlow?.awaitApproval&&!externalFlow.peerId){window.DropBridgeLayout?.show('devices');$('qr-toggle').scrollIntoView({block:'nearest',behavior:'instant'})}});await registerPairs().catch(()=>{});requestShortCode();if(isNative&&nativeMode==='host'){ $('nearby-visible-row').hidden=false;$('nearby-visible-status').hidden=false;if(startNearbyVisible){startNearbyVisible=false;$('nearby-visible').checked=true;setNearbyVisible(true)} }}renderPeers();changeMode(uiPrefs.mode,!host);if(host&&uiPrefs.mode==='chat')$('workspace-mode').value='normal';if(wasRejoining)notice('Reconnected to your approved room. Interrupted files must be sent again.');break;
 }
 case 'pong':clearTimeout(pingTimer);pingTimer=null;break;
 case 'resume-rejected':leaveResume(d.message||'Previous room session unavailable. Join again.');break;
 case 'trusted-challenge':await answerTrustedPreflight(d);break;
 case 'pending':if(shortGuest?.nearby&&!d.nearby){clearRoom();notice('Nearby protocol unavailable. Refresh and try again.');break}if(shortGuest?.trustedRecord&&!d.trusted){clearRoom();notice('Remembered-host protocol unavailable. Use a fresh invitation.');break}$('waiting-title').textContent='Waiting for approval…';$('waiting-detail').textContent='The room host needs to approve your device.';pendingGuestId=d.id;if(shortGuest&&d.short){Object.assign(shortGuest,{id:d.id,room:d.room,host:d.hostId});state(shortGuest.trustedRecord?'Verifying remembered host…':'Compare verification number');}else state('Awaiting host approval');break;
 case 'short-code':displayShortCode(d.code,d.pin,d.expiresIn);break;
 case 'trusted-pin':if(host&&shareHostIdentity&&/^\d{4}$/.test(d.pin)){$('trusted-room-pin').textContent=d.pin;$('trusted-room-pin-panel').hidden=false}break;
 case 'short-key':await handleShortKey(d);break;
 case 'error':if(rejoining)leaveResume(d.message||'Unable to reconnect.');else notice(d.message);break;
 case 'ended':{const trustedAttempt=!!shortGuest?.trustedRecord;clearRoom();notice(trustedAttempt?'Remembered host unavailable or invitation declined. Use a new invitation.':'Room ended or invitation declined.');break}
 case 'request':if(host){if(d.trusted){await handleTrustedRequest(d)}else if(d.short){await handleShortRequest(d);await startTrustCheck(d)}else{requests.set(d.id,d.name);renderRequests();await startTrustCheck(d)}}break;
 case 'trust-challenge':await onTrustChallenge(d);break;
 case 'trust-proof':if(host)await onTrustProof(d);break;
 case 'pending-gone':{if(externalFlow?.peerId===d.id)cancelExternalFlow();explicitSelection.delete(d.id);const usedShort=shortHosts.has(d.id)&&!shortHosts.get(d.id)?.trustedRecord&&!shortHosts.get(d.id)?.nearby;requests.delete(d.id);shortHosts.delete(d.id);pendingTrust.delete(d.id);renderRequests();if(host&&usedShort)requestShortCode();break}
 case 'roster':{
  awayGuests=host&&Array.isArray(d.away)?d.away.filter(x=>peerIdValid(x.id)&&typeof x.name==='string').slice(0,7):[];
  const ids=new Set(d.peers.map(x=>x.id));
  for(const [id,p] of peers)if(!ids.has(id)){closeRTC(p);peers.delete(id);selection.delete(id);explicitSelection.delete(id);if(externalFlow?.peerId===id){cancelExternalFlow();notice('Automatic share stopped: recipient disconnected. Choose the files again.')}for(const x of outgoing.values())if(x.peer===id){x.cancelled=true;x.cancelReason='Device disconnected';x.wake?.(false);x.resumeWake?.(null);x.set('Device disconnected')}for(const x of incoming.values())if(x.peer===id&&!x.done)finishIncoming(x,'Device disconnected')}
  for(const item of d.peers)if(item.id!==me){const p=peer(item.id);p.name=item.name;p.host=item.host;if(requests.has(item.id))requests.delete(item.id);await announce(p)}
  renderRequests();renderPeers();break;
 }
 case 'key':{
  const p=peer(d.from);if(p.key)return;const k=d.payload;
  p.key=await peerKey(identity,material,room,me,p.id,k.pub,k.proof);connectedPulse(p.name);p.remotePub=k.pub;p.maxReceive=Number.isSafeInteger(k.maxReceive)?Math.max(0,Math.min(MAX_DIRECT,k.maxReceive)):MAX_MEMORY;p.supportsRTC=k.rtc===true;if(!host&&p.host)explicitSelection.add(p.id);if([...peers.values()].filter(x=>x.key).length===1)selection.add(p.id);await announce(p);renderPeers();maybeSendExternal();packet(p,{t:'chat_file_capability',id:randomId()},'relay').catch(()=>{});packet(p,{t:'direct_share_capability',id:randomId()},'relay').catch(()=>{});requestFileTrust(p).catch(()=>{});await startRTC(p,uiPrefs.lanFirst?'local':'online');
  for(const s of p.signalQueue.splice(0))await handleSignal(p,s);break;
 }
 case 'signal':{const p=peer(d.from);if(!p.key){if(p.signalQueue.length<60)p.signalQueue.push(d.payload)}else await handleSignal(p,d.payload);break}
 case 'relay':{const p=peers.get(d.from);if(p?.key)queuePacket(p,d.payload,'relay');break}
 case 'limited':{for(const x of outgoing.values())if(x.peer===d.to&&!x.done){x.cancelled=true;x.cancelReason='Relay capacity reached; retry later.';x.wake?.(false);x.resumeWake?.(null);x.set(x.cancelReason)}break}
 }
}
function renderRequests(){const e=$('requests');e.replaceChildren();for(const [id,label] of requests){
 const row=el('div',undefined,'request'),ctx=shortHosts.get(id);
 row.append(el('p',label+' wants to connect.'));
 if(ctx?.trustedRecord){row.append(el('small',ctx.trustedVerified?'Remembered identity verified. Approve this join?':'Checking remembered-device identity…'));
 if(ctx.trustedVerified){const yes=button(ctx.sent?'Waiting for verification…':'Approve',()=>approveShort(ctx,false,true),'primary');yes.disabled=ctx.sent;row.append(yes)}
 }
 else if(ctx){row.append(el('p',ctx.nearby?'Nearby request · compare the number on the other device, then approve.':'Match this number with the joining computer.'),el('p',ctx.sas,'pair-code'));
  const trust=pendingTrust.get(id),canRemember=!!(trust?.verified&&!trust.trusted&&!ctx.sent);
  if(trust?.verified){const label=el('small','Verified device ID · '+trust.id.slice(0,12));label.title=trust.id;row.append(label)}
  if(canRemember)row.append(button('Codes match — approve & remember',()=>approveShort(ctx,true,true),'primary'));
  const yes=button(ctx.sent?'Waiting for verification…':'Codes match — approve',()=>approveShort(ctx,false,true),canRemember?'secondary':'primary');yes.disabled=ctx.sent;row.append(yes);
 }
 else {
  const trust=pendingTrust.get(id);
  if(trust?.verified){const label=el('small',(trust.trusted?'Remembered device':'Verified device ID')+' · '+trust.id.slice(0,12));label.title=trust.id;row.append(label)}
  else if(trust)row.append(el('small',trust.invalid?'Device ID proof failed. Approve only if you know this device.':'Verifying device ID…'));
  const canRemember=!!(trust?.verified&&!trust.trusted);
  if(canRemember)row.append(button('Approve & remember',()=>rememberAndApprove(id),'primary'));
  row.append(button('Approve',()=>approveRequest(id,true),canRemember?'secondary':'primary'));
 }
 row.append(button('Decline',()=>{send('deny',id);requests.delete(id);shortHosts.delete(id);pendingTrust.delete(id);renderRequests()}));e.append(row)
 }
 for(const guest of awayGuests){
  const row=el('div',undefined,'request');
  row.append(el('p',guest.name+' disconnected · waiting to reconnect'),button('Remove',()=>{send('kick',guest.id)},'linkbtn'));e.append(row);
 }
}
const HISTORY_KEY='dropbridge-connection-history-v1',historySeen=new Set();
function readConnectionHistory(){
 try{const a=JSON.parse(localStorage.getItem(HISTORY_KEY)||'[]');return Array.isArray(a)?a.filter(x=>x&&/^[a-f0-9]{64}$/i.test(x.id)&&typeof x.name==='string'&&Number.isFinite(x.seen)).slice(0,50):[]}catch{return []}
}
function noteVerifiedConnection(p){
 const id=p.verifiedFileIdentity?.id||p.rememberedId;
 if(!p.key||typeof id!=='string'||!/^[a-f0-9]{64}$/i.test(id)||historySeen.has(id))return;
 historySeen.add(id);
 const old=readConnectionHistory(),entry={id,name:String(p.name||'Device').slice(0,32),seen:Date.now()};
 try{localStorage.setItem(HISTORY_KEY,JSON.stringify([entry,...old.filter(x=>x.id!==id)].slice(0,50)))}catch{}
}
$('device-history-open').onclick=()=>{
 const list=$('device-history-list');list.replaceChildren();
 const history=readConnectionHistory();if(!history.length)list.append(el('small','No verified connections recorded yet.'));
 for(const item of history){const row=el('div',undefined,'file-row');row.append(el('b',item.name),el('small',new Date(item.seen).toLocaleString()+' · '+item.id.slice(0,12)));list.append(row)}
 $('device-history-dialog').showModal();
};
$('device-history-close').onclick=()=>$('device-history-dialog').close();
function renderPeers(){const list=$('peer-list'),targets=$('recipient-list');list.replaceChildren();targets.replaceChildren();$('count').textContent=peers.size+1;
 const own=el('div',undefined,'peer');own.append(el('span','YOU','avatar'),el('div',name()+(host?' • Host':''),'peer-info'));list.append(own);
 for(const p of peers.values()){noteVerifiedConnection(p);const row=el('div',undefined,'peer'),details=el('div',undefined,'peer-info');const network=networkOf(p);details.append(el('b',p.name),el('small',network.label,'route-label route-'+network.kind));
 if(network.kind==='direct'||network.kind==='unknown'){details.append(el('small','Server bypassed · LAN not confirmed','muted'))}
 if(network.kind==='local')details.append(el('small','Private-network route · server bypassed','muted'));
 if(p.autoAccept&&uiPrefs.autoFiles){let line=el('small',p.rememberedId?'Remembered device · auto-accept on':'Auto-accept on (this room)');line.className='trust-label';details.append(line,button('Revoke auto-accept',()=>pausePeerFiles(p),'linkbtn'))}
 else if(p.rememberedId)details.append(el('small','Remembered device · auto-accept paused','trust-label'),button('Allow files automatically',()=>allowPeerFiles(p),'linkbtn'))
 if(p.chatAutoScopes?.size)details.append(el('small','Chat files · auto-accept this session','trust-label'),button('Revoke chat auto-accept',()=>{p.chatAutoScopes.clear();renderPeers()},'linkbtn'));
 if(p.verifiedFileIdentity&&!p.rememberedId){const label=el('small','Verified ID · '+p.verifiedFileIdentity.id.slice(0,12),'muted');label.title=p.verifiedFileIdentity.id;details.append(label,button('Remember & auto-accept files',()=>rememberFilePeer(p).catch(()=>notice('Could not remember device. Try again.')),'linkbtn'))}
 row.append(el('span',p.name.slice(0,2).toUpperCase(),'avatar'),details);if(p.key&&p.supportsRTC&&!directReady(p)){details.append(button('Retry direct',()=>{p.rtcRetries=0;if(me<p.id)startRTC(p,config.stun?'online':'local',true).catch(()=>{});else signal(p,{reconnect:true,epoch:p.epoch});notice('Trying direct connection again…')},'linkbtn'))}if(host)row.append(button('Remove',()=>send('kick',p.id),'linkbtn'));list.append(row);
 const label=el('label',undefined,'recipient'),c=el('input');c.type='checkbox';c.checked=selection.has(p.id);c.disabled=!p.key;c.onchange=()=>{if(c.checked){selection.add(p.id);explicitSelection.add(p.id)}else{selection.delete(p.id);explicitSelection.delete(p.id);if(externalFlow?.peerId===p.id)cancelExternalFlow()}enable();selectExternalTarget()};label.append(c,el('span',p.name));targets.append(label)}
 if(!peers.size)targets.append(el('small','Invite or reconnect a device to send'));enable();updateRoomMode();renderConnectionBar();refreshChatTargets();
}
function enable(){$('send-text').disabled=textSending||!selected().length;$('send-clipboard').disabled=textSending||!selected().length;$('send-files').disabled=uiPrefs.mode==='clipboard'||filesSending||!selected().length||!files.length;updateExternalControls()}
function closeRTC(p){
 clearTimeout(p.localTimer);clearTimeout(p.retryTimer);p.localTimer=p.retryTimer=null;
 const dc=p.dc,pc=p.pc;p.dc=null;p.pc=null;p.network=null;
 if(dc){dc.onclose=dc.onopen=dc.onerror=dc.onmessage=null;try{dc.close()}catch{}}
 if(pc){pc.onicecandidate=pc.ondatachannel=pc.onconnectionstatechange=null;try{pc.close()}catch{}}
}
function askReconnect(p){
 if(!p.supportsRTC||!window.RTCPeerConnection||peers.get(p.id)!==p||directReady(p)||p.retryTimer)return;
 if(p.rtcRetries>=3)return;
 p.retryTimer=setTimeout(()=>{
  p.retryTimer=null;if(peers.get(p.id)!==p||directReady(p))return;
  p.rtcRetries++;
  if(me<p.id)startRTC(p,config.stun?'online':'local',true).catch(()=>{});
  else try{send('signal',p.id,{reconnect:true,epoch:p.epoch})}catch{}
 },1600);
}
function signal(p,msg){try{send('signal',p.id,msg)}catch{}}
function attachChannel(p,dc,epoch){
 if(p.epoch!==epoch){dc.close();return}
 p.dc=dc;dc.binaryType='arraybuffer';
 dc.onopen=()=>{if(p.dc!==dc||peers.get(p.id)!==p)return;clearTimeout(p.localTimer);clearTimeout(p.retryTimer);p.localTimer=p.retryTimer=null;p.rtcRetries=0;p.network={kind:'unknown',label:'Direct • encrypted',rttMs:null};renderPeers();inspectNetwork(p)};
 dc.onclose=()=>{if(p.dc!==dc||peers.get(p.id)!==p)return;p.network=null;renderPeers();askReconnect(p)};
 dc.onerror=()=>{if(p.dc===dc){renderPeers();if(dc.readyState!=='open')askReconnect(p)}};
 dc.onmessage=e=>{if(p.dc!==dc||peers.get(p.id)!==p)return;if(typeof e.data==='string')queuePacket(p,e.data,'direct');else queueChunk(p,new Uint8Array(e.data),'direct')};
}
function newRTC(p,mode,epoch){
 const saved=p.pendingCandidates.get(epoch)||[];closeRTC(p);p.epoch=epoch;p.mode=mode;p.pendingCandidates.clear();p.candidates=saved;
 const pc=new RTCPeerConnection({iceServers:mode==='online'&&config.stun?[{urls:config.stun}]:[]});
 p.pc=pc;p.directAttemptAt=performance.now();
 pc.onicecandidate=e=>{if(e.candidate&&p.pc===pc)signal(p,{epoch,mode,candidate:e.candidate.toJSON()})};
 pc.ondatachannel=e=>{if(p.pc===pc)attachChannel(p,e.channel,epoch);else e.channel.close()};
 pc.onconnectionstatechange=()=>{if(p.pc!==pc)return;renderPeers();if(['failed','disconnected','closed'].includes(pc.connectionState)&&!directReady(p))askReconnect(p);else inspectNetwork(p)};
 return pc;
}
async function startRTC(p,mode='local',force=false){
 if(me>=p.id||!window.RTCPeerConnection||!p.supportsRTC||(!force&&p.pc)||directReady(p))return;
 const epoch=p.epoch+1;
 try{
  const pc=newRTC(p,mode,epoch);attachChannel(p,pc.createDataChannel('dropbridge',{ordered:true}),epoch);
  await pc.setLocalDescription(await pc.createOffer());if(p.pc!==pc)return;
  signal(p,{epoch,mode,description:pc.localDescription.toJSON()});
  // Give local candidates a chance first. If they cannot connect, gather STUN and host candidates together.
  if(mode==='local'&&config.stun)p.localTimer=setTimeout(()=>{if(peers.get(p.id)===p&&p.pc===pc&&!directReady(p))startRTC(p,'online',true).catch(()=>{})},7000);
 }catch(e){console.warn('Direct connection unavailable:',e.message);renderPeers()}
}
async function handleSignal(p,s){
 if(!p.supportsRTC||!window.RTCPeerConnection||!s||typeof s!=='object')return;
 if(s.reconnect===true){if(me<p.id&&!directReady(p))askReconnect(p);return}
 const {epoch,mode,description,candidate}=s;
 if(!Number.isSafeInteger(epoch)||epoch<1||!['local','online'].includes(mode)||epoch<p.epoch)return;
 try{
  if(description?.type==='offer'&&me>p.id){
   if(epoch===p.epoch&&p.pc?.remoteDescription)return;
   const pc=newRTC(p,mode,epoch);
   await pc.setRemoteDescription(description);for(const c of p.candidates.splice(0))await pc.addIceCandidate(c).catch(()=>{});
   await pc.setLocalDescription(await pc.createAnswer());if(p.pc===pc)signal(p,{epoch,mode,description:pc.localDescription.toJSON()});
  }else if(description?.type==='answer'&&me<p.id&&epoch===p.epoch&&p.pc){
   const pc=p.pc;await pc.setRemoteDescription(description);for(const c of p.candidates.splice(0))await pc.addIceCandidate(c).catch(()=>{});
  }else if(candidate){
   if(epoch===p.epoch&&p.pc){if(p.pc.remoteDescription)await p.pc.addIceCandidate(candidate).catch(()=>{});else if(p.candidates.length<64)p.candidates.push(candidate)}
   else if(epoch>p.epoch&&epoch<=p.epoch+2){let list=p.pendingCandidates.get(epoch);if(!list){list=[];p.pendingCandidates.set(epoch,list)}if(list.length<64)list.push(candidate)}
  }
 }catch(e){console.warn('Direct negotiation unavailable:',e.message);askReconnect(p)}
}
// Decryption and disk writes are serialized per peer. Bound queued ciphertext
// so an approved but faulty peer cannot grow this promise chain indefinitely.
function queueInbound(p,encoded,route,isChunk){
 if(p.inboundBlocked)return;
 const size=typeof encoded==='string'?encoded.length*2:encoded.byteLength;
 p.inboundFrames??=0;p.inboundBytes??=0;
 if(p.inboundFrames>=512||p.inboundBytes+size>32*1024*1024){
  p.inboundBlocked=true;try{p.dc?.close()}catch{}
  notice('Device input limit reached. Remove and reconnect that device.');return;
 }
 p.inboundFrames++;p.inboundBytes+=size;const g=generation;
 p.queue=p.queue.then(async()=>{
  if(p.inboundBlocked||g!==generation||peers.get(p.id)!==p)return;
  if(isChunk){const m=await unpackChunk(p.key,room,p.id,me,encoded);if(g===generation)await handleChunk(p,m,route)}
  else{const m=await unpack(p.key,room,p.id,me,encoded);if(g===generation)await handlePacket(p,m,route)}
 }).catch(()=>{if(g===generation)notice('Rejected an invalid or corrupted message.')})
   .finally(()=>{p.inboundFrames--;p.inboundBytes-=size});
}
function queuePacket(p,encoded,route){queueInbound(p,encoded,route,false)}
function queueChunk(p,encoded,route){queueInbound(p,encoded,route,true)}
async function binaryPacket(p,x,seq,data,prepared=null){
 if(x.cancelled)throw Error('Cancelled');
 const encoded=prepared||await packChunk(p.key,room,me,p.id,x.id,seq,data);
 if(x.cancelled)throw Error('Cancelled');
 if(x.route==='direct'){
  const dc=p.dc;if(!directReady(p))throw Error('Direct connection closed. Retry transfer.');
  if(dc.bufferedAmount>4*1024*1024){x.set('Waiting for direct connection buffer…');await drainChannel(dc,x)}
  if(x.cancelled||dc.readyState!=='open')throw Error('Connection closed or transfer cancelled');
  dc.send(encoded);
 }else{
  if(ws?.readyState!==WebSocket.OPEN)throw Error('Relay disconnected');
  const start=Date.now();while(ws.bufferedAmount>(isNative&&config.lanMode?4:1)*1024*1024){if(x.cancelled||ws.readyState!==WebSocket.OPEN||Date.now()-start>30000)throw Error('Relay stalled or cancelled');await new Promise(r=>setTimeout(r,isNative&&config.lanMode?5:15))}
  const prefix=new TextEncoder().encode(p.id),frame=new Uint8Array(prefix.length+encoded.length);frame.set(prefix);frame.set(encoded,prefix.length);ws.send(frame);
 }
}
function drainChannel(dc,x){return new Promise((resolve,reject)=>{
 dc.bufferedAmountLowThreshold=2*1024*1024;
 let timer=null,poll=null,finished=false;
 const finish=err=>{if(finished)return;finished=true;clearTimeout(timer);clearInterval(poll);dc.removeEventListener('bufferedamountlow',ready);dc.removeEventListener('close',closed);err?reject(err):resolve()};
 const ready=()=>finish();const closed=()=>finish(Error('Direct channel closed'));
 dc.addEventListener('bufferedamountlow',ready);dc.addEventListener('close',closed);
 timer=setTimeout(()=>finish(Error('Direct channel stalled')),15000);
 poll=setInterval(()=>{if(x.cancelled||dc.readyState!=='open')closed();else if(dc.bufferedAmount<=dc.bufferedAmountLowThreshold)ready()},150);
 if(dc.bufferedAmount<=dc.bufferedAmountLowThreshold)ready();
})}
async function packet(p,m,route){
 const g=generation;if(!p.key||peers.get(p.id)!==p)throw Error('Device not verified');const encoded=await pack(p.key,room,me,p.id,m);if(g!==generation||peers.get(p.id)!==p)throw Error('Device disconnected');
 if(route==='direct'&&!directReady(p))throw Error('Direct connection closed. Retry transfer.');
 if((route==='direct'||!route)&&directReady(p)){
  const start=Date.now();while(p.dc.bufferedAmount>1024*1024){await new Promise(r=>setTimeout(r,20));if(Date.now()-start>15000||p.dc.readyState!=='open')throw Error('Direct connection stalled')}
  p.dc.send(encoded);return 'direct';
 }
 if(ws?.readyState!==WebSocket.OPEN)throw Error('Connection closed');
 const start=Date.now();while(ws.bufferedAmount>1024*1024){await new Promise(r=>setTimeout(r,20));if(Date.now()-start>15000||ws.readyState!==WebSocket.OPEN)throw Error('Relay stalled')}
 send('relay',p.id,encoded);return 'relay';
}
let bulkZipBusy=false;
function availableDownloads(){return [...$('transfers').children].map(card=>card.receivedDownload).filter(Boolean)}
function refreshBulkDownload(){
 const count=availableDownloads().length,b=$('download-all');b.hidden=!count;
 b.disabled=bulkZipBusy;b.textContent=bulkZipBusy?'Preparing ZIP…':'Download all ('+count+')';
}
async function downloadAll(){
 if(bulkZipBusy)return;
 const files=availableDownloads(),g=generation;if(!files.length)return;
 bulkZipBusy=true;refreshBulkDownload();
 const cancelled=()=>g!==generation||files.some(f=>!urls.has(f.url));
 try{
  const zip=await makeReceivedZip(files,{cancelled,progress:(n,total)=>{$('download-all').textContent='ZIP '+n+'/'+total+'…'}});
  if(cancelled())return;
  const filename='DropBridge-received-'+new Date().toISOString().slice(0,19).replace(/:/g,'-')+'.zip';
  if(await v3.saveBlob(zip,filename))return;
  const url=URL.createObjectURL(zip),a=el('a');a.href=url;a.download=filename;
  urls.add(url);document.body.append(a);a.click();a.remove();setTimeout(()=>{if(urls.delete(url))URL.revokeObjectURL(url)},60000);
  notice('ZIP download started. Individual files remain available.');
 }catch(e){if(!cancelled())notice('Could not prepare ZIP: '+e.message)}
 finally{bulkZipBusy=false;refreshBulkDownload()}
}
function clearableCard(card){return card.dataset.done==='1'&&!card.dispose}
function clearFinished(){
 let count=0;for(const card of [...$('transfers').children])if(clearableCard(card)){card.remove();count++}
 $('empty').hidden=!!$('transfers').children.length;notice(count?'Cleared '+count+' finished item'+(count===1?'':'s')+'. Active transfers and available downloads kept.':'No finished items to clear. Active transfers and available downloads are kept.');
}
function transferCard(title,subtitle,direction){
 const list=$('transfers');
 if(list.children.length>=MAX_INBOX){
  const oldest=[...list.children].reverse().find(clearableCard);
  if(oldest)oldest.remove();else throw Error('Inbox full. Download or discard finished files, or wait for active transfers.');
 }
 $('empty').hidden=true;const card=el('div',undefined,'transfer '+(direction==='out'?'transfer-out':'transfer-in')),head=el('h3',title),desc=el('small',subtitle),status=el('p'),actions=el('div');card.append(head,desc,status,actions);list.prepend(card);return {card,status,actions,subTitle:desc,set:s=>{setText(status,s);status.classList.toggle('transfer-success',/✓|Ready to download/.test(s))}};
}
function idFor(p,id){return p.id+':'+id}
function validId(id){return typeof id==='string'&&/^[A-Za-z0-9_-]{22}$/.test(id)}
async function sendText(clipboard=false){
 const text=$('text').value;if(textSending)return;if(!text.trim()){if(clipboard===true){$('text').focus();return notice('Paste clipboard or type the text first, then send it as clipboard.')}return notice('Enter some text first.');}
 const targets=selected();if(!targets.length)return notice('Select recipients.');
 const g=generation;textSending=true;enable();
 const sent=await sendTextPayload(text,targets,clipboard===true);
 if(g!==generation)return;textSending=false;if(sent.every(Boolean)&&$('text').value===text)$('text').value='';else if(!sent.every(Boolean))notice('Some deliveries were not confirmed. Draft kept; check recipients before resending.');enable();
}
async function sendTextPayload(text,targets,clipboard){
 return Promise.all(targets.map(async p=>{
  let x,id,timer;
  try{
   x=transferCard((clipboard?'Clipboard → ':'Text → ')+p.name,clipboard?'Clipboard message':'Encrypted message','out');
   id=randomId();x.peer=p.id;x.id=id;x.done=false;outgoing.set(idFor(p,id),x);x.set('Sending…');
   // Register before sending so a fast receipt cannot race the waiter.
   const confirmed=new Promise(resolve=>{
    x.confirm=ok=>{clearTimeout(timer);resolve(ok)};
    timer=setTimeout(()=>{x.done=true;x.set('Delivery not confirmed. Check before resending.');x.card.dataset.done='1';outgoing.delete(idFor(p,id));resolve(false)},15000);
   });
   await chatPacket(p,{t:'text',id,text,...(clipboard?{clipboard:true}:{})});
   return await confirmed;
  }catch(e){
   clearTimeout(timer);x?.confirm?.(false);
   if(x){x.done=true;x.set('Send failed');x.card.dataset.done='1';if(id)outgoing.delete(idFor(p,id))}
   notice(e.message);return false
  }
 }));
}
function markSeen(p,id){const key=idFor(p,id);if(seen.has(key))return false;seen.set(key,true);if(seen.size>1000)seen.delete(seen.keys().next().value);return true}
function addFileList(arr){
 const chosen=[];for(const f of arr)if(files.length<20){files.push(f);chosen.push(f)}renderFiles();
 if(uiPrefs.autoSend&&uiPrefs.mode==='normal'&&!filesSending&&chosen.length){
  const targets=eligibleAutoTargets(selected(),explicitSelection,peers,true);
  if(targets.length)sendFiles(chosen,targets,true);
  else notice('Automatic send needs an explicitly selected, connected recipient. Review the draft.');
 }
}
function renderFiles(){const list=$('selected-files');list.replaceChildren();files.forEach((f,i)=>{const row=el('div',undefined,'file-row');row.append(el('span',f.name+' · '+bytes(f.size)),button('×',()=>{files.splice(i,1);renderFiles()},'linkbtn'));list.append(row)});enable()}
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitAck(x,expected){
 if(x.cancelled)throw Error(x.cancelReason||'Transfer cancelled');
 if(x.ack>=expected)return;
 await new Promise((resolve,reject)=>{
  let finished=false;const start=performance.now();let timer;
  const finish=err=>{if(finished)return;finished=true;clearInterval(timer);x.wake=null;err?reject(err):resolve()};
  x.waitTarget=expected;x.wake=ok=>finish(ok?null:Error(x.cancelReason||'Transfer cancelled'));
  timer=setInterval(()=>{
   if(x.cancelled)finish(Error(x.cancelReason||'Transfer cancelled'));
   else if(x.ack>=expected)finish();
   else if(expected===-1&&performance.now()-start>120000)finish(Error('Acceptance timed out'));
   else if(expected>=0&&performance.now()-Math.max(start,x.lastAckAt||0)>15000)finish(Error('Transfer stalled'));
   else if(expected>=0&&x.route==='direct'&&!directReady(peers.get(x.peer)))finish(Error('Direct link interrupted'));
   else if(expected>=0&&performance.now()-Math.max(start,x.lastAckAt||0)>4000)x.set('Waiting for receiver… · '+bytes(Math.min(x.size,(x.ack+1)*CHUNK))+' / '+bytes(x.size));
  },200);
 });
}
function resumeQuery(p,x,route){return new Promise((resolve,reject)=>{
 const nonce=randomId();x.resumeNonce=nonce;
 let timer;const finish=value=>{clearTimeout(timer);x.resumeWake=null;x.resumeNonce=null;value?resolve(value):reject(Error('Unable to resume transfer'))};
 x.resumeWake=finish;timer=setTimeout(()=>finish(null),8000);
 packet(p,{t:'resume',id:x.id,nonce,route},'relay').catch(()=>finish(null));
})}
async function recoverFile(p,x,error){
 if(x.cancelled||peers.get(p.id)!==p||ws?.readyState!==WebSocket.OPEN)throw error;
 for(;x.retries<3;){
  x.retries++;x.set('Connection interrupted · recovering ('+x.retries+'/3)…');
  await sleep(600*x.retries);if(x.cancelled)throw Error(x.cancelReason||'Cancelled');
  let route=directReady(p)?'direct':'relay';
  if(x.retries>1&&x.size<=Math.min(MAX_RELAY,config.relayFileLimit))route='relay';
  if(route==='relay'&&x.size>Math.min(MAX_RELAY,config.relayFileLimit)){
   askReconnect(p);
   const end=performance.now()+12000;
   while(performance.now()<end&&!directReady(p)&&!x.cancelled)await sleep(200);
   if(x.cancelled)throw Error(x.cancelReason||'Cancelled');
   if(!directReady(p))continue;route='direct';
  }
  try{
   const answer=await resumeQuery(p,x,route);
   if(answer.stage==='complete')return {complete:true};
   if(answer.stage!=='receiving')throw Error('Receiver no longer has the active transfer');
   const total=Math.ceil(x.size/CHUNK);
   if(!Number.isSafeInteger(answer.next)||answer.next<0||answer.next>total||answer.next>x.sent+1||answer.route!==route)throw Error('Invalid recovery position');
   x.route=route;x.subTitle.textContent=bytes(x.size)+' • '+routeLabel(p,route);x.ack=answer.next-1;x.sent=answer.next-1;x.lastAckAt=performance.now();
   x.set('Resumed at '+bytes(Math.min(x.size,answer.next*CHUNK))+' · '+routeLabel(p,route));
   return {next:answer.next};
  }catch(e){if(x.cancelled)throw Error(x.cancelReason||'Cancelled')}
 }
 throw Error('Connection could not recover. Retry the file when both devices are online.');
}
function progressStatus(x,offset,force=false){
 const now=performance.now();if(!force&&now-(x.lastUI||0)<130)return;x.lastUI=now;
 x.progress.value=offset;const elapsed=Math.max((now-x.started)/1000,.001),rate=offset/elapsed,eta=rate>0?Math.max(0,Math.ceil((x.size-offset)/rate)):0;
 const fmt=eta>=60?Math.floor(eta/60)+'m '+eta%60+'s':eta+'s';
 x.set(bytes(offset)+' / '+bytes(x.size)+' · '+bytes(rate)+'/s'+(offset<x.size?' · '+fmt+' left':''));
}
async function preferDirect(p,f,cancelled=()=>false){
 if(directReady(p))return true;
 if(!p.supportsRTC)return false;
 const start=p.directAttemptAt||performance.now(),max=f.size>MAX_RELAY?22000:13000;
 while(performance.now()-start<max){if(directReady(p))return true;if(cancelled()||peers.get(p.id)!==p)return false;await new Promise(r=>setTimeout(r,100))}
 return directReady(p);
}
async function offerFile(p,f,chatScope=null,directShare=false){
 if(chatScope&&!p.chatFiles)throw Error('Recipient needs a newer version for chat attachments');
 const g=generation,x=transferCard(f.name+' → '+p.name,bytes(f.size)+' • Selecting route','out');
 if(chatScope)addChatAttachment(x,p,chatScope==='all'?'all':p.id,f.name,true);else showInbox();
 x.set('Checking best available connection…');
 let cancelled=false;x.actions.append(button('Cancel',()=>{cancelled=true;x.set('Cancelled');x.card.dataset.done='1';x.actions.replaceChildren()},'danger'));
 let route=preferNativeLanRelay(isNative,config.lanMode,f.size,Math.min(MAX_RELAY,config.relayFileLimit,p.maxReceive))?'relay':(await preferDirect(p,f,()=>cancelled||generation!==g)?'direct':'relay');
 if(cancelled)return false;if(g!==generation){x.set('Connection interrupted; send again after reconnecting.');x.card.dataset.done='1';x.actions.replaceChildren();return null}
 x.actions.replaceChildren();
 if(peers.get(p.id)!==p){x.set('Device disconnected');x.card.dataset.done='1';return null}
 const limit=route==='direct'?Math.min(MAX_DIRECT,p.maxReceive):Math.min(config.relayFileLimit,MAX_RELAY,p.maxReceive);
 x.subTitle.textContent=bytes(f.size)+' • '+routeLabel(p,route);
 if(f.size>limit){x.set('File too large for '+route+' or receiver. Max '+bytes(limit));x.card.dataset.done='1';return null}
 const id=randomId(),k=idFor(p,id);let delivered=false;Object.assign(x,{peer:p.id,id,route,file:f,size:f.size,ack:-2,sent:-1,cancelled:false,retries:0});
 outgoing.set(k,x);const progress=el('progress');progress.max=f.size||1;progress.value=0;x.card.append(progress);x.progress=progress;
 x.set('Waiting for acceptance');
 x.actions.append(button('Cancel',()=>{x.cancelled=true;x.cancelReason='Cancelled';x.wake?.(false);x.resumeWake?.(null);packet(p,{t:'cancel',id}).catch(()=>{});x.set('Cancelled')},'danger'));
 try{
  await packet(p,{t:'offer',id,name:f.name.slice(0,180),size:f.size,route,...(chatScope?{chatFile:true,chatScope}:{}),...(directShare?{directShare:true}:{})},route);
  await waitAck(x,-1);x.started=performance.now();x.lastAckAt=x.started;x.set('Transferring…');
  const total=Math.ceil(f.size/CHUNK);let seq=0,done=false;
  while(!done){
   try{
    while(seq<total){
     if(x.cancelled)throw Error(x.cancelReason||'Cancelled');
     const windowSize=x.route==='direct'?WINDOW_DIRECT:(isNative&&config.lanMode?WINDOW_LAN:WINDOW_RELAY);
     if(seq-(x.ack+1)>=windowSize)await waitAck(x,Math.min(seq-1,seq-windowSize+ACK_EVERY-1));
     if(x.route==='direct'||(x.route==='relay'&&isNative&&config.lanMode)){
      // Read/encrypt a bounded set in parallel, but send in strict sequence.
      // Limit prepared data to the spare ACK window; recovery can discard it.
      const batch=await prepareDirectBatch(f,seq,windowSize-(seq-(x.ack+1)),
       (n,data)=>packChunk(p.key,room,me,p.id,x.id,n,data));
      for(const encoded of batch){if(x.cancelled)throw Error(x.cancelReason||'Cancelled');x.sent=seq;await binaryPacket(p,x,seq,null,encoded);seq++}
     }else{
      const offset=seq*CHUNK,data=new Uint8Array(await f.slice(offset,offset+CHUNK).arrayBuffer());x.sent=seq;
      await binaryPacket(p,x,seq,data);seq++;
     }
    }
    if(seq)await waitAck(x,seq-1);
    x.sent=seq;await packet(p,{t:'finish',id,seq},x.route);await waitAck(x,seq);done=true;
   }catch(e){
    const resumed=await recoverFile(p,x,e);if(resumed.complete)done=true;else seq=resumed.next;
   }
  }
  delivered=true;progress.value=f.size||1;const elapsed=Math.max((performance.now()-x.started)/1000,.001);x.set('Delivered ✓ · '+bytes(f.size/elapsed)+'/s avg'+(x.retries?' · recovered':''));
 }catch(e){x.set(e.message);packet(p,{t:'cancel',id}).catch(()=>{});if(!x.cancelled&&peers.get(p.id)===p)x.card.dataset.retry='true'}
 finally{x.done=true;x.card.dataset.done='1';x.actions.replaceChildren();outgoing.delete(k);if(x.card.dataset.retry==='true')x.actions.append(button('Retry file',()=>{if(f.externalId){if(filesSending)return notice('A file transfer is already in progress.');if(!externalFiles.some(e=>e.id===f.externalId))return notice('This queued file is no longer available.');if(peers.get(p.id)!==p||!p.key)return notice('Recipient disconnected. Review the queued file again.');if(uiPrefs.mode!=='normal')return notice('Switch to Normal mode to retry this file.');cancelExternalFlow();x.actions.replaceChildren();sendFiles([f],[p],false,directShare).catch(e=>notice(e.message));return}x.actions.replaceChildren();offerFile(p,f,chatScope,directShare).catch(e=>notice(e.message))},'secondary'))} return delivered;
}
async function sendFiles(batch=null,recipients=null,automatic=false,directShare=false){
 if(filesSending||uiPrefs.mode==='clipboard')return;
 const targets=recipients||selected(),chosen=batch||files.slice(),g=generation;if(!targets.length||!chosen.length)return notice('Select files and recipients');
 if(automatic&&(!eligibleAutoTargets(targets,explicitSelection,peers,!directShare).length||(directShare&&targets.some(p=>!p.directShare))))return notice('Recipient changed. Review and send again.');
 const wasDraft=new Set(files);
 filesSending=true;files=files.filter(f=>!chosen.includes(f));renderFiles();
 const status=$('file-batch-status');status.hidden=false;let finished=0;const successful=new Map(chosen.map(f=>[f,0])),unoffered=new Map(chosen.map(f=>[f,0]));
 const total=targets.length*chosen.length;setText(status,'Processing '+total+' file transfer'+(total===1?'':'s')+'…');
 try{await Promise.all(targets.map(async p=>{for(const f of chosen){if(g!==generation||peers.get(p.id)!==p)break;try{const result=await offerFile(p,f,null,directShare||!!(f.externalId&&p.directShare));if(result===true)successful.set(f,successful.get(f)+1);else if(result===null)unoffered.set(f,unoffered.get(f)+1)}catch(e){notice(e.message)}finally{if(g===generation){finished++;setText(status,finished+' / '+total+' processed · see Transfers for results')}}}}))}
 finally{if(g===generation){
  for(const f of chosen)if(f.externalId&&successful.get(f)===targets.length)await removeExternalFile(f.externalId).catch(()=>{});
  const unsent=chosen.filter(f=>wasDraft.has(f)&&!f.externalId&&unoffered.get(f)===targets.length&&!files.includes(f));
  for(const f of unsent)if(files.length<20)files.push(f);
  if(unsent.length){renderFiles();notice('Unconfirmed files kept in the draft. Check the receiver before resending.')}
  filesSending=false;status.hidden=true;enable();maybeSendExternal()
 }}
}
function finishIncoming(x,status){
 if(x.done)return;x.done=true;x.card.dataset.done='1';x.set(status);x.actions.replaceChildren();
 if(x.reserved){receivedBytes=Math.max(0,receivedBytes-x.size);x.reserved=false}
 if(x.writer){const writer=x.writer;x.writer=null;writer.abort().catch(()=>{})}
 x.parts=[];incoming.delete(x.key);
}
async function acceptFile(p,x,always=false,toDisk=false){
 if(x.accepted||x.accepting||x.done)return;
 if(!toDisk&&receivedBytes+x.size>MAX_MEMORY){x.set('Memory limit reached. Discard a completed file or choose Save to disk.');if(always&&!x.chatFile)p.autoAccept=false;renderPeers();return}
 if(toDisk&&!CAN_SAVE){x.set('Direct-to-disk saving is not supported in this browser.');return}
 x.accepting=true;
 if(toDisk){
  try{
   const writer=await v3.writer(x.name,x.size);
   if(x.done){await writer.abort();return}
   x.writer=writer;
  }catch(e){x.accepting=false;if(!x.done)x.set(e.name==='AbortError'?'Save cancelled. Accept or decline.':'Cannot open destination. Choose another location.');return}
 }
 if(x.done){x.accepting=false;return}
 if(always&&x.chatFile){(p.chatAutoScopes??=new Set()).add(x.chatScope);renderPeers()}
 if(always&&!x.chatFile&&uiPrefs.autoFiles){if(p.rememberedId)pausedFileTrust.delete(p.rememberedId);p.autoAccept=true;renderPeers()}
 x.accepted=true;x.accepting=false;
 if(!x.writer){receivedBytes+=x.size;x.reserved=true}
 x.started=performance.now();x.lastChunkAt=x.started;
 x.actions.replaceChildren(button('Cancel',()=>{finishIncoming(x,'Cancelled');packet(p,{t:'cancel',id:x.id}).catch(()=>{})},'danger'));
 x.progress=el('progress');x.progress.max=x.size||1;x.progress.value=0;x.card.append(x.progress);x.set(x.writer?'Receiving directly to disk…':'Receiving…');
 x.lastAckSent=0;const acceptance={t:'ack',id:x.id,seq:-1,dataRoute:x.route};
 try{await packet(p,acceptance,x.route)}catch{try{await packet(p,acceptance,'relay')}catch{/* status stays accepted; receiver can recover */}}
}
async function ackIncoming(p,inc,force=false){
 const now=performance.now();
 if(!force&&inc.seq%ACK_EVERY!==0&&inc.offset!==inc.size&&now-(inc.lastAckSent||0)<850)return;
 if(inc.ackBusy)return;
 inc.ackBusy=true;inc.lastAckSent=now;const seq=inc.seq-1,route=inc.route;
 try{await packet(p,{t:'ack',id:inc.id,seq},route)}catch{/* Keep verified bytes for recovery. */}
 finally{inc.ackBusy=false}
}
async function handleChunk(p,m,route){
 const inc=incoming.get(idFor(p,m.id));if(!inc?.accepted||inc.done)return;
 if(inc.route!==route)return; // a late frame on an abandoned route is harmless
 if(m.seq!==inc.seq){await ackIncoming(p,inc,true);return} // duplicate/gap: resend next expected prefix
 if(m.data.length!==Math.min(CHUNK,inc.size-inc.offset)||!m.data.length){finishIncoming(inc,'Invalid file chunk');await packet(p,{t:'cancel',id:m.id}).catch(()=>{});return}
 try{if(inc.writer)await inc.writer.write(m.data);else inc.parts.push(m.data)}
 catch(e){finishIncoming(inc,'Unable to receive file: '+e.message);packet(p,{t:'cancel',id:m.id}).catch(()=>{});return}
 if(inc.done)return;
 inc.offset+=m.data.length;inc.seq++;inc.lastChunkAt=performance.now();progressStatus(inc,inc.offset,inc.offset===inc.size);
 await ackIncoming(p,inc);
}
async function handlePacket(p,m,route){
 if(!m||!validId(m.id)||typeof m.t!=='string')return;
 const key=idFor(p,m.id),out=outgoing.get(key),inc=incoming.get(key);
 switch(m.t){
 case 'file-trust-challenge':await answerFileTrust(p,m).catch(()=>{});break;
 case 'file-trust-proof':await verifyFileTrust(p,m).catch(()=>{});break;
 case 'trusted-pair':await guestPairGrant(p,m.handle).catch(()=>{});break;
 case 'direct_share_capability':if(!p.directShare){p.directShare=true;updateExternalControls();packet(p,{t:'direct_share_capability',id:randomId()},'relay').catch(()=>{});maybeSendExternal()}break;
 case 'chat_file_capability':if(!p.chatFiles){p.chatFiles=true;packet(p,{t:'chat_file_capability',id:randomId()},'relay').catch(()=>{});if(chatVisible())chatStatus()}break;
 case 'chat':{
  if(typeof m.text!=='string'||!m.text.trim()||m.text.length>CHAT_TEXT_MAX||!['all','direct'].includes(m.scope))return;
  if(markSeen(p,m.id))addChat({id:m.id,target:m.scope==='all'?'all':p.id,text:m.text,name:p.name,own:false,time:Date.now()});
  await chatPacket(p,{t:'chat_received',id:m.id}).catch(()=>{});break;
 }
 case 'chat_received':{
  const item=chatHistory.find(x=>x.own&&x.id===m.id&&x.recipients?.includes(p.id));
  if(item){item.acked.add(p.id);if(chatVisible())renderChat()}break;
 }
 case 'chat_typing':{
  if(!['all','direct'].includes(m.scope))return;
  chatTyping.set(p.id,{name:p.name,target:m.scope==='all'?'all':p.id,until:Date.now()+3500});
  if(chatVisible())chatStatus();break;
 }
 case 'text':{
  if(typeof m.text!=='string'||m.text.length>16000||!markSeen(p,m.id))return;
  const x=transferCard((m.clipboard===true?'Clipboard from ':'Text from ')+p.name,m.clipboard===true?'Clipboard message':'Encrypted message','in');x.card.insertBefore(el('pre',m.text),x.actions);x.set('Received');x.actions.append(button('Copy',()=>copy(m.text)));
  try{const url=new URL(m.text.trim());if(['https:','http:'].includes(url.protocol)){const a=el('a','Open link ↗');a.href=url.href;a.target='_blank';a.rel='noopener noreferrer';x.actions.append(a)}}catch{}
  if(isNative&&m.clipboard===true&&nativeReceivePeers.has(p.id)&&selection.has(p.id)){
   try{const result=await nativeCall('receive',{text:m.text});x.set(result.copied?'Copied to Windows clipboard ✓':'Received · auto-copy skipped. Tap Copy if intended.')}catch{x.set('Received · Windows clipboard busy. Tap Copy.')}
  }
  x.card.dataset.done='1';notice('New text received from '+p.name+'. Open Inbox.');if(uiPrefs.autoTransfers)showInbox();await packet(p,{t:'received',id:m.id});break;
 }
 case 'received':if(out&&!out.file){out.confirm?.(true);out.done=true;out.set('Delivered ✓');out.card.dataset.done='1';outgoing.delete(key)}break;
 case 'offer':{
  if(inc||!markSeen(p,m.id)||typeof m.name!=='string'||!Number.isSafeInteger(m.size)||m.size<0||!['direct','relay'].includes(m.route)||m.route!==route||m.size>(m.route==='direct'?MAX_RECEIVE:Math.min(MAX_RELAY,config.relayFileLimit))){await packet(p,{t:'decline',id:m.id});return}
  if(incoming.size>=12)return packet(p,{t:'decline',id:m.id});
  const safeName=m.name.replace(/[\\/\x00-\x1f]/g,'_').slice(0,180)||'download';
  const x=transferCard(safeName+' ← '+p.name,bytes(m.size)+' • '+routeLabel(p,m.route),'in');
  const chatFile=m.chatFile===true,directShare=m.directShare===true;
  Object.assign(x,{peer:p.id,key,id:m.id,size:m.size,name:safeName,route:m.route,parts:[],offset:0,seq:0,accepted:false,chatFile,directShare,chatScope:m.chatScope==='all'?'all':'direct'});incoming.set(key,x);
  x.set('Accept this file?');
  if(chatFile){addChatAttachment(x,p,m.chatScope==='all'?'all':p.id,safeName,false);notice(p.name+' sent a chat attachment. Approve in Chat or Transfers.')}
  else notice(p.name+' wants to send a file. Open Inbox.');
  // A chat attachment can be approved in the conversation itself. Keep the
  // active chat open until its action buttons have been rendered; otherwise
  // closing it here prevents the attachment observer from updating the bubble.
  const activeChat=chatFile&&chatVisible();
  if(uiPrefs.autoTransfers&&!activeChat){if(chatVisible())closeChat(false);window.DropBridgeLayout?.show('transfers')}
  const memoryAvailable=receivedBytes+x.size<=MAX_MEMORY;
  if(memoryAvailable){
   x.actions.append(button('Accept once',()=>acceptFile(p,x,false,false),'primary'));
   if(chatFile){x.actions.append(button('Always accept (this session)',()=>acceptFile(p,x,true,false),'secondary'));x.card.append(el('small','Applies only to this sender in this connected session. Revoke in Devices.'))}
   if(!chatFile&&!directShare&&uiPrefs.autoFiles){x.actions.append(button('Always accept',()=>acceptFile(p,x,true,false),'secondary'));
   const hint=el('small','Always accept allows this device to send files for this room only. You can revoke it in Devices.');x.card.append(hint)}
  }
  if(CAN_SAVE)x.actions.append(button(x.size>MAX_MEMORY?'Save & accept':'Save to disk',()=>acceptFile(p,x,false,true),memoryAvailable?'secondary':'primary'));
  x.actions.append(button('Decline',()=>{finishIncoming(x,'Declined');packet(p,{t:'decline',id:x.id}).catch(()=>{})},'linkbtn'));
  if(!memoryAvailable)x.set(CAN_SAVE?'Choose where to save this file.':'Receiver memory is full; decline or discard completed files.');
  if(chatFile&&!directShare&&p.chatAutoScopes?.has(x.chatScope)&&uiPrefs.mode!=='clipboard'&&memoryAvailable){x.set('Automatically accepted for this chat session');await acceptFile(p,x,false,false)}
  else if(!chatFile&&!directShare&&uiPrefs.autoFiles&&uiPrefs.mode!=='clipboard'&&p.autoAccept&&memoryAvailable){x.set(p.rememberedId?'Automatically accepted from remembered device':'Automatically accepted for this room');await acceptFile(p,x,false,false)}
  setTimeout(()=>{if(!x.done&&!x.accepted&&!x.accepting){finishIncoming(x,'Offer expired');packet(p,{t:'decline',id:x.id}).catch(()=>{})}},120000);break;
 }
 case 'resume':{
  if(!validId(m.nonce)||!['relay','direct'].includes(m.route))return;
  const completed=completedIncoming.get(key);
  let reply={t:'resume_state',id:m.id,nonce:m.nonce,stage:'unknown',next:0,route:m.route};
  if(completed){reply.stage='complete';reply.next=completed.next}
  else if(inc?.accepted&&!inc.done&&(m.route==='direct'?directReady(p):inc.size<=Math.min(MAX_RELAY,config.relayFileLimit))){
   inc.route=m.route;inc.lastChunkAt=performance.now();inc.subTitle.textContent=bytes(inc.size)+' • '+routeLabel(p,m.route);inc.set('Resuming at '+bytes(inc.offset));
   reply.stage='receiving';reply.next=inc.seq;
  }
  await packet(p,reply,'relay').catch(()=>{});break;
 }
 case 'resume_state':if(out?.resumeWake&&m.nonce===out.resumeNonce&&route==='relay')out.resumeWake(m);break;
 case 'finish':{
  const completed=completedIncoming.get(key);
  if(completed&&m.seq===completed.next){await packet(p,{t:'ack',id:m.id,seq:m.seq},route).catch(()=>{});break}
  if(!inc?.accepted||inc.done||inc.route!==route||inc.offset!==inc.size||m.seq!==inc.seq)return;
  const elapsed=Math.max((performance.now()-inc.started)/1000,.001),speed=bytes(inc.size/elapsed)+'/s avg';
  if(inc.writer){
   try{await inc.writer.close();inc.writer=null;if(inc.done)return;inc.done=true;incoming.delete(key);inc.card.dataset.done='1';inc.actions.replaceChildren();inc.set('Saved to disk ✓ · '+speed)}
   catch(e){finishIncoming(inc,'Unable to save: '+e.message);await packet(p,{t:'cancel',id:m.id});return}
  }else{
   const blob=new Blob(inc.parts,{type:'application/octet-stream'}),url=URL.createObjectURL(blob);urls.add(url);inc.done=true;inc.parts=[];incoming.delete(key);inc.card.dataset.done='1';
   inc.set('Ready to download · '+speed);inc.actions.replaceChildren();
   const a=el('a','Download file ↓');a.href=url;a.download=inc.name;
   a.addEventListener('click',async event=>{event.preventDefault();
    const handled=await v3.saveBlob(blob,inc.name);
    if(!handled){const fallback=el('a');fallback.href=url;fallback.download=inc.name;fallback.click()}
   });
   inc.card.receivedDownload={name:inc.name,blob,url};refreshBulkDownload();
   const discard=()=>{inc.card.receivedDownload=null;refreshBulkDownload();if(urls.delete(url)){URL.revokeObjectURL(url);if(inc.reserved){receivedBytes=Math.max(0,receivedBytes-inc.size);inc.reserved=false}}inc.actions.replaceChildren();inc.card.dispose=null;inc.set('File discarded')};
   inc.card.dispose=discard;inc.actions.append(a,button('Discard',discard,'linkbtn'));
  }
  inc.progress.value=inc.size||1;completedIncoming.set(key,{next:inc.seq});if(completedIncoming.size>1000)completedIncoming.delete(completedIncoming.keys().next().value);await packet(p,{t:'ack',id:m.id,seq:m.seq},inc.route).catch(()=>{});break;
 }
 case 'ack':if(out?.file&&(out.route===route||(m.seq===-1&&route==='relay'&&m.dataRoute===out.route))&&Number.isInteger(m.seq)&&m.seq>=-1&&m.seq<=out.sent){
   if(m.seq>out.ack){out.lastAckAt=performance.now();out.ack=m.seq}if(out.started&&m.seq>=0)progressStatus(out,Math.min(out.size,(m.seq+1)*CHUNK),m.seq>=Math.ceil(out.file.size/CHUNK)-1);
   if(out.wake&&out.ack>=out.waitTarget)out.wake(true);
  }break;
 case 'decline':case 'cancel':
  if(out){out.cancelled=true;out.cancelReason=m.t==='decline'?'Declined':'Cancelled';out.wake?.(false);out.resumeWake?.(null);out.set(out.cancelReason)}
  if(inc)finishIncoming(inc,'Cancelled');break;
 }
}
$('trusted-pin').addEventListener('input',()=>{$('trusted-pin').value=$('trusted-pin').value.replace(/[^0-9]/g,'').slice(0,4)});
$('trusted-pin').addEventListener('keydown',e=>{if(e.key==='Enter'&&!e.isComposing){e.preventDefault();startTrustedJoin()}});
$('trusted-join').onclick=()=>startTrustedJoin();
$('trusted-pin-rotate').onclick=()=>{if(host&&me)send('trusted-pin-rotate')};
$('trusted-cancel').onclick=()=>{selectedTrustedHost=null;$('trusted-pin-form').hidden=true;$('trusted-pin').value=''};
$('code').addEventListener('input',()=>{$('pair-pin-row').hidden=!shortCodeOf($('code').value);if($('pair-pin-row').hidden)$('pair-pin').value=''});
$('pair-pin').addEventListener('input',()=>{$('pair-pin').value=$('pair-pin').value.replace(/[^0-9]/g,'').slice(0,4)});
for(const id of ['code','pair-pin'])$(id).addEventListener('keydown',e=>{if(e.key==='Enter'&&!e.isComposing){e.preventDefault();setup(false)}});
$('inbox-jump').onclick=()=>{if(window.DropBridgeLayout)showInbox();else $('transfers').scrollIntoView({behavior:'smooth',block:'start'})};$('create').onclick=()=>createPreferredRoom();$('create-online').onclick=()=>createPreferredRoom(true);$('receive-direct').onclick=startReceiveDirect;$('join').onclick=()=>setup(false);$('cancel-join').onclick=clearRoom;$('leave').onclick=clearRoom;
$('short-pair-generate').onclick=requestShortCode;$('copy-invite').onclick=()=>copy(inviteLink());$('copy-code').onclick=()=>copy(secret);$('show-code').onclick=()=>{const p=$('phrase');p.hidden=!p.hidden;p.textContent=p.hidden?'':secret;$('show-code').textContent=p.hidden?'Show full invite code':'Hide full invite code'};
$('all').onclick=()=>{for(const p of peers.values())if(p.key){selection.add(p.id);explicitSelection.add(p.id)}renderPeers();selectExternalTarget()};$('none').onclick=()=>{selection.clear();explicitSelection.clear();if(externalFlow?.peerId)cancelExternalFlow();renderPeers()};
$('send-text').onclick=()=>sendText(false);$('send-clipboard').onclick=()=>sendText(true);$('send-files').onclick=()=>sendFiles();
$('text').addEventListener('keydown',e=>{if(e.key==='Enter'&&!e.shiftKey&&!e.isComposing&&e.keyCode!==229){e.preventDefault();sendText()}});
$('workspace-mode').onchange=()=>changeMode($('workspace-mode').value);
$('chat-mode').onchange=()=>changeMode($('chat-mode').value);
$('chat-open').onclick=()=>changeMode('chat');$('chat-back').onclick=()=>closeChat();$('chat-send').onclick=()=>{if(chatDraft)commitChatDraft();if($('chat-input').value.trim())sendChat()};
$('chat-attach').onclick=()=>{$('chat-files').click()};$('chat-files').onchange=()=>{const chosen=[...$('chat-files').files];$('chat-files').value='';chooseChatFiles(chosen)};$('chat-media-picker').onclick=()=>{$('chat-media-files').click()};$('chat-media-files').onchange=()=>{const chosen=[...$('chat-media-files').files];$('chat-media-files').value='';chooseChatFiles(chosen)};$('chat-file-draft-send').onclick=commitChatDraft;$('chat-file-draft-cancel').onclick=clearChatDraft;
$('qr-toggle').onclick=()=>setQR($('qr').hidden);
function openSettings(){const d=$('settings-dialog');syncSettings();if(!d.open)d.showModal()}
$('settings-open').onclick=openSettings;$('clipboard-settings').onclick=openSettings;$('settings-close').onclick=()=>$('settings-dialog').close();
$('lan-first').onchange=async()=>{try{await changeConnectionPreference($('lan-first').checked?'auto':'online');v3.setConnectionDisplay(connectionPreference)}catch(e){notice(e.message)}syncSettings()};
$('auto-transfers').onchange=()=>{uiPrefs.autoTransfers=$('auto-transfers').checked;saveUiPrefs()};
$('auto-files').onchange=()=>{uiPrefs.autoFiles=$('auto-files').checked;saveUiPrefs();if(me){renderPeers();notice(uiPrefs.autoFiles?'Automatic files enabled for verified remembered devices only.':'Automatic file acceptance is off.')}};
$('auto-send').onchange=()=>{uiPrefs.autoSend=$('auto-send').checked;saveUiPrefs();notice(uiPrefs.autoSend?'New attachments auto-send only to your selected verified recipients.':'New attachments require Send. Existing drafts are unchanged.')};
document.body.dataset.workspaceMode=uiPrefs.mode;syncSettings();
$('chat-input').maxLength=CHAT_TEXT_MAX;$('chat-input').addEventListener('input',()=>{const input=$('chat-input');input.style.height='42px';input.style.height=Math.min(100,Math.max(42,input.scrollHeight))+'px';typingChat()});
$('chat-input').addEventListener('keydown',e=>{if(e.key==='Enter'&&!e.shiftKey&&!e.isComposing&&e.keyCode!==229){e.preventDefault();$('chat-send').click()}});
if(window.visualViewport){const syncChatViewport=()=>{if(chatVisible()){$('chat-screen').style.setProperty('--chat-viewport-height',window.visualViewport.height+'px');$('chat-screen').style.setProperty('--chat-viewport-top',window.visualViewport.offsetTop+'px')}};window.visualViewport.addEventListener('resize',syncChatViewport);window.visualViewport.addEventListener('scroll',syncChatViewport)}
$('chat-target').onchange=()=>{if(chatDraft)clearChatDraft();chatSelectionExplicit=true;chatTarget=$('chat-target').value;chatExplicitPeers=new Set(chatTargets().map(p=>p.id));chatUnread.delete(chatTarget);refreshChatTargets();renderChat(true)};
document.addEventListener('keydown',e=>{if(e.key==='Escape'&&chatVisible())closeChat()});
setInterval(()=>{for(const [id,x] of chatTyping)if(x.until<=Date.now())chatTyping.delete(id);if(chatVisible())chatStatus()},1000);

$('paste').onclick=async()=>{try{$('text').value=(isNative?(await nativeCall('paste')).text:await navigator.clipboard.readText()).slice(0,16000)}catch{$('text').focus();notice('Clipboard permission unavailable. Press paste in the text box.')}};
$('dropzone').onclick=e=>{if(e.target!==$('files'))$('files').click()};$('dropzone').onkeydown=e=>{if(e.key==='Enter'||e.key===' '){e.preventDefault();$('files').click()}};$('files').onchange=()=>{addFileList($('files').files);$('files').value=''};
$('media-picker').onclick=()=>{$('media-files').click()};$('media-files').onchange=()=>{addFileList($('media-files').files);$('media-files').value=''};
$('dropzone').ondragover=e=>{e.preventDefault();$('dropzone').classList.add('drag')};$('dropzone').ondragleave=()=>$('dropzone').classList.remove('drag');$('dropzone').ondrop=e=>{e.preventDefault();$('dropzone').classList.remove('drag');addFileList(e.dataTransfer.files)};
$('device').value=loadDeviceName();
$('device').addEventListener('change',saveDeviceName);
$('clear-finished').onclick=clearFinished;
$('download-all').onclick=downloadAll;
const capHint=$('direct-limit');if(capHint)capHint.textContent='Up to '+bytes(MAX_RECEIVE)+' direct · '+bytes(Math.min(MAX_RELAY,config.relayFileLimit))+(isNative&&config.lanMode?' LAN relay':' online relay');
if(!isSecureContext||!globalThis.crypto?.subtle){$('secure-warning').hidden=false;$('create').disabled=true;$('join').disabled=true}
function consumeInvite(){
 try{
  if(!location.hash.startsWith('#join='))return;
  const invitationCode=location.hash.slice(6);history.replaceState(null,'',location.pathname);
  if(!validId(invitationCode)){notice('This invitation is invalid. Ask the host for a new link.');return}
  if(!$('room').hidden||!$('waiting').hidden){notice('Leave the current room before joining another.');return}
  $('code').value=invitationCode;$('pair-pin-row').hidden=true;$('invite-remember').checked=$('remember-join').checked;$('invite-banner').hidden=false;
  $('invite-banner').scrollIntoView({block:'start',behavior:'smooth'});
 }catch{}
}
$('invite-remember').onchange=()=>{$('remember-join').checked=$('invite-remember').checked;$('remember-join').dispatchEvent(new Event('change'))};
$('invite-join').onclick=()=>setup(false);
$('invite-dismiss').onclick=()=>{$('invite-banner').hidden=true;$('code').value=''};
applyPairPrefs();consumeInvite();window.addEventListener('hashchange',consumeInvite);
function inspectRoomNetwork(){if(!me||document.hidden)return;for(const p of peers.values())if(p.key)inspectNetwork(p)}
setInterval(inspectRoomNetwork,3000);
document.addEventListener('visibilitychange',inspectRoomNetwork);
setInterval(()=>{for(const x of incoming.values())if(x.accepted&&!x.done){
  const p=peers.get(x.peer),idle=performance.now()-(x.lastChunkAt||x.started);
  if(idle>120000){finishIncoming(x,'Transfer timed out');if(p)packet(p,{t:'cancel',id:x.id}).catch(()=>{})}
  else if(idle>10000)x.set('Waiting for sender to recover · '+bytes(x.offset)+' / '+bytes(x.size));
  else if(p&&x.seq>0&&performance.now()-(x.lastAckSent||0)>1500)ackIncoming(p,x,true);
}},1000);
function nativeControlCall(action,options={}){const task=nativeControl.then(()=>nativeCall(action,options));nativeControl=task.catch(()=>{});return task}
function resetNativeSync(){
 nativeEpoch++;nativeConfiguring=0;nativeSendPeers.clear();nativeReceivePeers.clear();
 if($('native-send'))$('native-send').checked=false;
 if($('native-receive'))$('native-receive').checked=false;
 if($('native-words'))$('native-words').checked=false;
 if($('native-status'))$('native-status').textContent='Clipboard sync paused';
 nativeControlCall('pause').catch(()=>{});
}
async function configureNativeSync(){
 const g=generation,epoch=++nativeEpoch,targets=selected();
 const sendOn=$('native-send').checked,receiveOn=$('native-receive').checked;
 if((sendOn||receiveOn)&&!targets.length){resetNativeSync();notice('Select trusted recipients before enabling clipboard sync.');return}
 nativeConfiguring=epoch;$('native-status').textContent='Enabling clipboard sync…';
 // An explicit toggle authorizes the selected devices at this moment only.
 // Adding a new recipient later never silently expands this permission.
 if(!sendOn)nativeSendPeers.clear();else if(!nativeSendPeers.size)nativeSendPeers=new Set(targets.map(p=>p.id));
 if(!receiveOn)nativeReceivePeers.clear();else if(!nativeReceivePeers.size)nativeReceivePeers=new Set(targets.map(p=>p.id));
 try{
  const status=await nativeControlCall('configure',{send:sendOn,receive:receiveOn,allowSingleWords:$('native-words').checked});
  if(g!==generation||epoch!==nativeEpoch)return
  $('native-status').textContent=status.send?'Enabled · copy new ordinary text now':status.receive?'Enabled · waiting for incoming clipboard messages':'Clipboard sync paused';
 }catch{if(epoch===nativeEpoch){resetNativeSync();$('native-status').textContent='Clipboard unavailable. Re-enable after copying ordinary text.';notice('Windows clipboard unavailable. Try again.')}}
 finally{if(nativeConfiguring===epoch)nativeConfiguring=0}
}
async function pollNativeClipboard(){
 if(nativePolling||nativeConfiguring||!me||(!nativeSendPeers.size&&!nativeReceivePeers.size))return;
 nativePolling=true;const g=generation,epoch=nativeEpoch;
 try{
  const status=await nativeCall(nativeSendPeers.size&&selected().some(p=>nativeSendPeers.has(p.id))?'poll':'status');
  if(g!==generation||epoch!==nativeEpoch)return;
  if(!status.send&&nativeSendPeers.size){nativeSendPeers.clear();$('native-send').checked=false}
  if(!status.receive&&nativeReceivePeers.size){nativeReceivePeers.clear();$('native-receive').checked=false}
  if(!status.send&&!status.receive){$('native-status').textContent='Clipboard sync paused';$('native-words').checked=false;}
  if(status.skipped)$('native-status').textContent='Skipped single word, code, unsupported text or possible secret. Review the single-word option or send manually.';
  const targets=selected().filter(p=>nativeSendPeers.has(p.id));
  if(status.send&&status.text&&targets.length){
   const sent=await sendTextPayload(status.text,targets,true);
   if(g===generation&&epoch===nativeEpoch)$('native-status').textContent=sent.every(Boolean)?'Latest clipboard text sent · check recipient Transfers':'Clipboard delivery failed. Paste and Send as clipboard to retry.';
  }
 }catch{if(g===generation&&epoch===nativeEpoch)$('native-status').textContent='Clipboard unavailable; retrying'}
 finally{nativePolling=false}
}
$('remember-join').addEventListener('change',async()=>{
 $('invite-remember').checked=$('remember-join').checked;savePairPref('remember',$('remember-join').checked);
 if(!$('remember-join').checked){$('join-device-id').textContent='';return}
 try{const d=await getDeviceIdentity();if($('remember-join').checked){$('join-device-id').textContent='Your device ID: '+d.id.slice(0,12);$('join-device-id').title=d.id}}catch{$('remember-join').checked=false;$('invite-remember').checked=false;notice('Persistent device ID unavailable in this browser.')}
});
applyPairPrefs();
$('host-file-identity').addEventListener('change',()=>savePairPref('shareIdentity',$('host-file-identity').checked));
for(const id of ['trust-auto','web-trust-auto'])$(id).addEventListener('change',()=>{
 const value=$(id).checked;$('trust-auto').checked=value;$('web-trust-auto').checked=value;savePairPref('autoApprove',value);allowRememberedAuto=value;
 if(host&&me){renderRequests();scheduleRegisterPairs()}
});

if(isNative){
 $('desktop-update-settings').hidden=false;
 let availableUpdate=null,updateReady=false,updateBusy=false;
 const updateText=t=>{$('update-status-text').textContent=t};
 async function checkUpdates(silent=false){
  if(updateBusy)return;
  updateBusy=true;$('update-check').disabled=true;
  try{
   const r=await nativeCall('update-check');availableUpdate=r.update;updateReady=false;
   $('update-action').hidden=!availableUpdate?.canInstall;
   $('update-action').textContent='Download update';
   $('update-banner').hidden=!availableUpdate;
   if(availableUpdate){
    $('update-banner-text').textContent='DropBridge '+availableUpdate.version+' is available.';
    updateText(availableUpdate.canInstall?'Version '+availableUpdate.version+' is available.':'Update available, but signed installer updates are not configured for this release.');
   }else updateText('You are on the latest stable version.');
  }catch(e){if(!silent)updateText('Could not check for updates. Check your connection.')}
  finally{updateBusy=false;$('update-check').disabled=false}
 }
 $('update-open').onclick=()=>{openSettings();$('desktop-update-settings').scrollIntoView({block:'nearest'})};
 $('update-check').onclick=()=>checkUpdates();
 $('update-action').onclick=async()=>{
  if(updateBusy||!availableUpdate?.canInstall)return;
  if(me){updateText('Leave the room before installing an update.');return}
  updateBusy=true;$('update-action').disabled=true;
  try{
   if(updateReady){await nativeCall('update-install');updateText('Opening installer and closing DropBridge…');return}
   await nativeCall('update-stage',{tag:availableUpdate.tag});
   for(;;){
    const s=await nativeCall('update-status');
    if(s.state==='ready'){updateReady=true;$('update-action').textContent='Install & restart';updateText('Verified update ready. Leave the room before installing.');break}
    if(s.state==='error')throw Error(s.error);
    updateText(s.total?'Downloading · '+Math.floor(100*s.bytes/s.total)+'%':'Preparing signed update…');
    await sleep(700);
   }
  }catch(e){updateText(e.message||'Update failed.');updateReady=false;$('update-action').textContent='Download update'}
  finally{updateBusy=false;$('update-action').disabled=false}
 };
 try{
  const last=Number(localStorage.getItem('dropbridge-update-check')||0);
  if(Date.now()-last>24*3600*1000){localStorage.setItem('dropbridge-update-check',String(Date.now()));setTimeout(()=>checkUpdates(true),3000)}
 }catch{}
 $('native-identity').hidden=false;$('native-room-trust').hidden=false;$('external-start-room').onclick=()=>startExternalSenderRoom();$('external-cancel-auto').onclick=()=>{cancelExternalFlow();notice('Automatic share cancelled. Files stay in the Windows queue.')};$('external-send').onclick=sendExternalQueued;$('external-review').onclick=addExternalDraft;$('external-chat-ready').onclick=addExternalDraft;window.DropBridgeExternalShareWake=()=>checkExternalFiles().catch(()=>{});setInterval(checkExternalFiles,1400);checkExternalFiles();$('nearby-panel').hidden=false;$('nearby-options').hidden=false;$('nearby-scan').onclick=scanNearby;$('nearby-host').onclick=hostNearby;$('nearby-visible').onchange=()=>setNearbyVisible($('nearby-visible').checked);
 $('native-mode').textContent=nativeMode==='online'||nativeBase.startsWith('https://')?'Online · local direct preferred, online fallback':'Local LAN · '+nativeBase+' · no internet required';
 if(nativeMode){
  const modeSelect=$('native-mode-select');
  const modeFields=()=>{$('native-adapter-row').hidden=modeSelect.value!=='host';$('native-address-row').hidden=modeSelect.value!=='join'};
  nativeCall('mode-info').then(info=>{
   $('native-mode-controls').hidden=false;
   modeSelect.value=info.preference||info.mode;
   connectionPreference=pendingConnection()||uiPrefs.connectionChoice||modeSelect.value;modeSelect.value=connectionPreference;v3.setConnectionDisplay(connectionPreference);
   $('native-mode-reason').textContent=info.reason;
   const select=$('native-adapter');select.replaceChildren();
   for(const adapter of info.adapters){const option=el('option',adapter.name+' · '+adapter.address);option.value=adapter.address;select.append(option)}
   if(info.address&&info.mode==='host')select.value=info.address;
   if(info.mode==='join')$('native-address').value=info.address;
   modeFields();
   if(pendingConnection()&&$('room').hidden&&$('waiting').hidden)applyPendingNativeConnection().catch(e=>notice(e.message));
  }).catch(()=>{});
  modeSelect.onchange=modeFields;
  $('native-mode-apply').onclick=async()=>{
   const button=$('native-mode-apply');button.disabled=true;$('create').disabled=true;$('join').disabled=true;
   $('native-mode-reason').textContent=modeSelect.value==='auto'?'Checking best available connection…':'Changing connection…';
   try{
    await pairPrefsPending;await saveDeviceName();
    await nativeCall('mode-set',{mode:modeSelect.value,address:modeSelect.value==='host'?$('native-adapter').value:modeSelect.value==='join'?$('native-address').value.trim():null});
    await nativeCall('workspace-preferences-set',{connectionChoice:modeSelect.value});savePendingConnection(null);
    const code=$('code').value.trim();
    location.replace('/'+(validId(code)?'#join='+code:''));
   }catch(e){$('native-mode-reason').textContent=e.message;button.disabled=false;$('create').disabled=false;$('join').disabled=false}
  };
 }

 getDeviceIdentity().then(d=>{$('native-device-id').textContent=d.id.slice(0,12);$('native-device-id').title=d.id}).catch(()=>{$('native-device-id').textContent='Unavailable'});
 renderTrustList();
 $('native-clipboard').hidden=false;$('web-clipboard-settings').hidden=true;$('clipboard-summary').hidden=false;
 $('native-send').addEventListener('change',configureNativeSync);
 $('native-receive').addEventListener('change',configureNativeSync);
 $('native-words').addEventListener('change',configureNativeSync);
 $('native-pause').onclick=resetNativeSync;
 // A native wake also requests a poll while WebView2's visible-page timer is throttled.
 window.DropBridgeClipboardWake=()=>{pollNativeClipboard().catch(()=>{})};
 setInterval(pollNativeClipboard,1000);
 document.addEventListener('visibilitychange',window.DropBridgeClipboardWake);
 window.addEventListener('focus',window.DropBridgeClipboardWake);
}
let configLoaded=false;
async function loadConfig(timeout=6000){
 const controller=new AbortController(),timer=setTimeout(()=>controller.abort(),timeout);
 try{
  const r=await fetch('/config',{signal:controller.signal});if(!r.ok)throw Error('Configuration unavailable');
  const c=await r.json();if(typeof c.stun!=='string'||!Number.isSafeInteger(c.relayFileLimit)||c.relayFileLimit<1)throw Error('Invalid configuration');
  config=c;configLoaded=true;if(capHint)capHint.textContent='Up to '+bytes(MAX_RECEIVE)+' direct · '+bytes(Math.min(MAX_RELAY,config.relayFileLimit))+(isNative&&config.lanMode?' LAN relay':' online relay');
 }catch{}finally{clearTimeout(timer)}
}
const configReady=loadConfig();
if(!isNative){
 renderTrustList();
 window.addEventListener('storage',event=>{
  if(event.key!=='dropbridge-file-trust-v1'&&event.key!==null)return;
  const trusted=new Set(browserFileTrust().map(d=>d.id));
  for(const p of peers.values())if(p.rememberedId&&!trusted.has(p.rememberedId)){
   forgottenFileTrust.add(p.rememberedId);pausedFileTrust.add(p.rememberedId);p.rememberedId=null;p.autoAccept=false
  }
  renderPeers();renderTrustList();scheduleRegisterPairs()
 });
}
if(isSecureContext&&globalThis.crypto?.subtle){if(!restoreNearbyAction()){restoreGuestSession();if(isNative)setTimeout(()=>{if(!me&&!$('setup').hidden)scanNearby()},400)}}
document.addEventListener('visibilitychange',checkGuestConnection);
window.addEventListener('focus',()=>{if($('setup')&&!$('setup').hidden)renderTrustedHosts().catch(()=>{})});
window.addEventListener('pageshow',checkGuestConnection);
window.addEventListener('online',checkGuestConnection);
setInterval(checkGuestConnection,20000);
