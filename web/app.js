import {randomId,roomFromSecret,keyMaterial,makeIdentity,proof,peerKey,pack,unpack,packChunk,unpackChunk,CHUNK_SIZE,bytesToB64,b64ToBytes,shortPairKey} from './crypto.js';
import {classifyPeer,roomMode} from './network.js';
import {prepareDirectBatch} from './transfer.js';
import {browserDevice} from './device_identity.js';
const $=id=>document.getElementById(id), el=(tag,text,cls)=>{const e=document.createElement(tag);if(text!==undefined)e.textContent=text;if(cls)e.className=cls;return e};
const nativeToken=document.querySelector('meta[name="dropbridge-native-token"]')?.content||'';
const nativeBase=document.querySelector('meta[name="dropbridge-native-base"]')?.content||location.origin;
const isNative=!!nativeToken;
const nativeMode=document.querySelector('meta[name="dropbridge-native-mode"]')?.content||'';
const PUBLIC_BASE='https://dropbridge-6oq8.onrender.com';
let nativeSendPeers=new Set(),nativeReceivePeers=new Set(),nativePolling=false,nativeEpoch=0,nativeControl=Promise.resolve(),nativeConfiguring=0;
let joinIdentity=null,pendingGuestId=null,allowRememberedAuto=true;
const pendingTrust=new Map();
async function nativeCall(action,options={}){
 const res=await fetch('/native/clipboard',{method:'POST',headers:{'Content-Type':'application/json','X-DropBridge-Native':nativeToken},body:JSON.stringify({action,...options})});
 if(!res.ok){let error;try{error=(await res.json()).error}catch{}throw Error(error||'Windows service unavailable')}
 return res.json();
}
const IS_MOBILE=/Android|iPhone|iPad|Mobile/i.test(navigator.userAgent);
const MAX_MEMORY=(IS_MOBILE?128:256)*1024*1024,MAX_DIRECT=1024*1024*1024,MAX_RELAY=(isNative&&nativeBase.startsWith("http://")?256:50)*1024*1024,CHUNK=CHUNK_SIZE,ACK_EVERY=8,WINDOW_DIRECT=64,WINDOW_RELAY=24,MAX_INBOX=100;
const CAN_SAVE=typeof window.showSaveFilePicker==='function'&&isSecureContext;
const MAX_RECEIVE=CAN_SAVE?MAX_DIRECT:MAX_MEMORY;
let ws,room,secret,me,host=false,identity,material,config={stun:'',relayFileLimit:MAX_RELAY},generation=0;
const peers=new Map(),selection=new Set(),requests=new Map(),incoming=new Map(),outgoing=new Map(),urls=new Set(),seen=new Map(),completedIncoming=new Map();
let files=[],receivedBytes=0, noticeTimer, wsQueue=Promise.resolve(), localProof,textSending=false;
const chatHistory=[],chatUnread=new Map(),chatTyping=new Map(),CHAT_MAX=250,CHAT_TEXT_MAX=4000;
let shortGuest=null,shortExpiry=null,shortRequestTimer=null;const shortHosts=new Map();
let chatTarget='all',chatSending=false,typingAt=0;
const chatTargets=()=>chatTarget==='all'?[...peers.values()].filter(p=>p.key):[peers.get(chatTarget)].filter(p=>p?.key);
const chatVisible=()=>!$('chat-screen').hidden;
function chatCount(){const n=[...chatUnread.values()].reduce((a,b)=>a+b,0);$('chat-unread').hidden=!n;$('chat-unread').textContent=n>99?'99+':String(n)}
function chatStatus(){
 const ts=chatTargets(),typing=[...chatTyping.values()].filter(x=>x.until>Date.now()&&x.target===chatTarget).map(x=>x.name);
 $('chat-status').textContent=typing.length?typing.join(', ')+' typing…':ts.length?ts.length+' connected · encrypted · this room only':'No connected recipients';
 $('chat-send').disabled=chatSending||!ts.length||!$('chat-input').value.trim();
}
function refreshChatTargets(){
 const select=$('chat-target');if(!select)return;
 if(chatTarget!=='all'&&!peers.get(chatTarget)?.key)chatTarget='all';
 const opts=[el('option','Everyone in room')];opts[0].value='all';
 for(const p of peers.values())if(p.key){const o=el('option',p.name);o.value=p.id;opts.push(o)}
 for(const o of opts){const n=chatUnread.get(o.value)||0;if(n)o.textContent+=' ('+n+' new)'}
 select.replaceChildren(...opts);select.value=chatTarget;chatCount();chatStatus();
}
function renderChat(forceBottom=false){
 const box=$('chat-messages');const atBottom=box.scrollHeight-box.scrollTop-box.clientHeight<85;
 box.replaceChildren();const items=chatHistory.filter(m=>m.target===chatTarget);
 if(!items.length){box.append(el('p','No messages yet. Say hello!','chat-empty'))}
 for(const m of items){
  const row=el('div',undefined,'chat-message'+(m.own?' own':''));const bubble=el('div',undefined,'chat-bubble');
  bubble.append(el('div',m.own?'You':m.name,'chat-sender'),el('div',m.text,'chat-text'));
  const time=new Date(m.time).toLocaleTimeString([], {hour:'2-digit',minute:'2-digit'});
  const status=m.own?(m.acked.size===m.recipients.length?' · Delivered ✓':m.failed?' · Not delivered to all':' · '+m.acked.size+'/'+m.recipients.length+' delivered'):'';
  bubble.append(el('div',time+status,'chat-meta'));row.append(bubble);box.append(row)
 }
 if(forceBottom||atBottom)box.scrollTop=box.scrollHeight;
}
function openChat(){if(!me)return;$('chat-screen').hidden=false;document.body.classList.add('chat-open');chatUnread.delete(chatTarget);refreshChatTargets();renderChat(true);if(!IS_MOBILE)$('chat-input').focus()}
function closeChat(){if(!chatVisible())return;$('chat-screen').hidden=true;document.body.classList.remove('chat-open');$('chat-open').focus()}
function resetChat(){closeChat();chatHistory.length=0;chatUnread.clear();chatTyping.clear();chatTarget='all';chatSending=false;typingAt=0;$('chat-input').value='';$('chat-messages').replaceChildren();refreshChatTargets()}
function addChat(m){chatHistory.push(m);if(chatHistory.length>CHAT_MAX)chatHistory.shift();if(chatVisible()&&chatTarget===m.target){renderChat(true)}else if(!m.own){chatUnread.set(m.target,(chatUnread.get(m.target)||0)+1);refreshChatTargets()}}
async function chatPacket(p,m){try{return await packet(p,m)}catch(e){if(!p.key||peers.get(p.id)!==p)throw e;return packet(p,m,'relay')}}
async function sendChat(){
 const text=$('chat-input').value.trim(),targets=chatTargets();if(chatSending||!text||!targets.length)return;
 const g=generation,target=chatTarget,id=randomId(),m={id,target,text,own:true,time:Date.now(),recipients:targets.map(p=>p.id),acked:new Set(),failed:false};
 chatSending=true;$('chat-input').value='';addChat(m);chatStatus();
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
function showInbox(){if(!chatVisible())window.DropBridgeLayout?.show('transfers')}
function state(text,on=false){$('state').textContent=text;$('state-dot').classList.toggle('online',on)}
const directReady=p=>p?.dc?.readyState==='open'&&!['closed','failed','disconnected'].includes(p?.pc?.connectionState)&&!['closed','failed','disconnected'].includes(p?.pc?.iceConnectionState);
const defaultNetwork=p=>p?.key?{kind:'relay',label:isNative&&config.lanMode?'LAN relay ready':'Encrypted relay ready',rttMs:null}:{kind:'connecting',label:'Verifying device…',rttMs:null};
function networkOf(p){return directReady(p)?(p.network||{kind:'unknown',label:'Direct • encrypted',rttMs:null}):defaultNetwork(p)}
function updateRoomMode(){
 if(!me||$('room').hidden)return;
 const mode=roomMode([...peers.values()].map(networkOf));
 const label=isNative&&config.lanMode&&mode==='Online relay'?'LAN relay':typeof mode==='string'?mode:'Private room';state(label,true);const title=$('room-title');if(title)title.textContent=label;const detail=$('room-description');if(detail)detail.textContent=label==='Local mode'?'Private room · Local peer-to-peer transfer':label==='LAN relay'?'Offline LAN · Encrypted local relay':label==='Online relay'?'Private room · Encrypted server relay':label==='Online direct'?'Private room · Direct peer-to-peer transfer':label==='Mixed mode'?'Private room · Different routes for different devices':'Choose devices and send a file or message.';
}
async function inspectNetwork(p){
 if(!p.key||peers.get(p.id)!==p)return;
 const old=networkOf(p),pc=p.pc,dc=p.dc;
 let n=directReady(p)?await classifyPeer(pc,dc).catch(()=>({kind:'unknown',label:'Direct • encrypted',rttMs:null})):defaultNetwork(p);
 if(peers.get(p.id)!==p||pc!==p.pc||dc!==p.dc)return;
 p.network=n;if(old.kind!==n.kind||old.label!==n.label)renderPeers();else updateRoomMode();
}
function routeLabel(p,route){if(route==='relay')return isNative&&config.lanMode?'LAN relay':'Server relay';const n=networkOf(p);return n.kind==='local'?'Local direct':n.kind==='relay'?'TURN relay':n.kind==='direct'?'Online direct':'Direct (route unverified)'}
function name(){return $('device').value.trim().slice(0,32)||(/Android|iPhone/i.test(navigator.userAgent)?'My phone':'My computer')}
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
 const g=generation;$('short-pair-details').hidden=true;clearTimeout(shortExpiry);$('short-pair-info').textContent='Short code used. Compare the verification number below.';const ctx={id:d.id,name:d.name,pub:d.pub,local:await makeIdentity()};
 const derived=await shortPairKey(ctx.local,d.pub,room,me,d.id,ctx.local.pub,d.pub);
 if(g!==generation)return;Object.assign(ctx,derived);shortHosts.set(d.id,ctx);
 requests.set(d.id,d.name);renderRequests();send('short-key',d.id,{pub:ctx.local.pub});
}
async function approveShort(ctx,remember=false){
 if(ctx.sent)return;ctx.remember=remember;ctx.sent=true;ctx.nonce=randomId();renderRequests();
 try{const wrapped=await pack(ctx.key,room,me,ctx.id,{secret,nonce:ctx.nonce});if(shortHosts.get(ctx.id)!==ctx)return;send('short-key',ctx.id,{wrapped})}
 catch(e){ctx.sent=false;renderRequests();notice('Could not approve short connection.')}
}
async function handleShortKey(d){
 if(host){
  const ctx=shortHosts.get(d.from);if(!ctx?.sent||typeof d.payload?.ready!=='string')return;
  try{const ready=await unpack(ctx.key,room,ctx.id,me,d.payload.ready);if(ready.nonce!==ctx.nonce||shortHosts.get(ctx.id)!==ctx)return;
    const trust=pendingTrust.get(ctx.id);
    if(ctx.remember&&trust?.verified){try{await nativeCall('device-remember',{pub:trust.pub,challenge:trust.challenge,signature:trust.signature,name:trust.name});await renderTrustList()}catch{notice('Device approval succeeded, but remembering failed.')}}
    if(shortHosts.get(ctx.id)!==ctx)return;
    send('approve',ctx.id);shortHosts.delete(ctx.id);pendingTrust.delete(ctx.id);requests.delete(ctx.id);renderRequests();requestShortCode()}catch{notice('Short pairing verification failed. Decline and try again.')}
 }else if(shortGuest){
  const g=shortGuest;if(d.from!==g.host)return;
  if(typeof d.payload?.pub==='string'&&!g.key){
   const derived=await shortPairKey(g.local,d.payload.pub,g.room,g.host,g.id,d.payload.pub,g.local.pub);
   if(g!==shortGuest)return;Object.assign(g,derived);renderGuestVerification()
  }else if(typeof d.payload?.wrapped==='string'&&g.key){g.wrapped=d.payload.wrapped;await finishShortGuest()}
 }
}
async function getDeviceIdentity(){
 if(!isNative)return browserDevice();
 const info=await nativeCall('device-info');
 return {...info,sign:async challenge=>(await nativeCall('device-sign',{challenge})).signature};
}
function validPub(pub){return typeof pub==='string'&&/^[A-Za-z0-9_-]{87}$/.test(pub)}
async function renderTrustList(){
 if(!isNative)return;
 try{
  const {devices}=await nativeCall('device-list');
  for(const id of ['native-trust-home','native-trust-room']){
   const list=$(id);if(!list)continue;list.replaceChildren();
   if(!devices.length)list.append(el('small','No remembered devices yet.'));
   for(const d of devices){
    const row=el('div',undefined,'file-row');const name=el('span',d.name+' · '+d.id.slice(0,12));name.title=d.id;
    row.append(name,button('Forget',async()=>{await nativeCall('device-revoke',{id:d.id});renderTrustList().catch(()=>{});notice('Device forgotten for future joins.')},'linkbtn'));list.append(row);
   }
  }
 }catch{}
}
function approveRequest(id){
 if(!requests.has(id))return;
 send('approve',id);requests.delete(id);pendingTrust.delete(id);renderRequests();
}
async function startTrustCheck(d){
 if(!isNative||!validPub(d.devicePub))return;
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
  const result=await nativeCall('device-check',{pub:ctx.pub,challenge:ctx.challenge,signature:proof.signature});
  if(g!==generation||pendingTrust.get(d.from)!==ctx||!requests.has(d.from))return;
  if(!result.valid){ctx.invalid=true;renderRequests();return}
  ctx.verified=true;ctx.signature=proof.signature;ctx.id=result.id;ctx.trusted=result.trusted;
  if(result.trusted&&allowRememberedAuto){
   const short=shortHosts.get(d.from);
   if(short){
    // The verified device signature includes the exact guest ephemeral key.
    // Therefore the wrapped invitation is encrypted only to the remembered
    // device, not a substituted short-pair key. Guest still confirms SAS.
    if(ctx.challenge.pair!==short.pub)throw Error('Short key mismatch');
    await approveShort(short);renderRequests();notice('Remembered device verified. Guest must still match the pairing number.');
   }else{approveRequest(d.from);notice('Remembered device connected: '+ctx.name)}
  }else renderRequests();
 }catch{ctx.invalid=true;renderRequests()}
}
async function rememberAndApprove(id){
 const ctx=pendingTrust.get(id),g=generation;
 if(!ctx?.verified||!requests.has(id))return;
 try{
  await nativeCall('device-remember',{pub:ctx.pub,challenge:ctx.challenge,signature:ctx.signature,name:ctx.name});
  if(g===generation&&pendingTrust.get(id)===ctx){approveRequest(id);await renderTrustList();notice('Device remembered. Future verified joins can be auto-approved.')}
 }catch{notice('Could not remember device. You can approve it once.')}
}
function inviteLink(){return nativeBase+'/#join='+secret}
function invitation(value){const s=value.trim();if(/^[A-Za-z0-9_-]{22}$/.test(s))return s;try{const u=new URL(s);if(u.origin===nativeBase&&u.hash.startsWith('#join='))return u.hash.slice(6)}catch{}throw Error('Paste the complete invitation code or this website’s invite link.')}
function renderInvite(){const q=$('qr');q.replaceChildren();
 if(nativeMode==='host'||nativeMode==='join'){
  q.hidden=true;$('copy-invite').textContent='Copy Windows LAN invite';$('invite-instructions').textContent='Offline Windows LAN: on the other PC choose Join offline LAN, enter '+new URL(nativeBase).hostname+', then use the room code/PIN below. For phone browser pairing, leave this room and choose Online or Auto.';return
 }
 q.hidden=false;$('copy-invite').textContent='Copy invite link';$('invite-instructions').textContent='Scan with your phone camera, open the website, then tap Join. If the free server is waking, wait for the page to load.';
if(typeof qrcode!=='function'){q.textContent='QR unavailable — copy invite';return}const qr=qrcode(0,'M');qr.addData(inviteLink());qr.make();const img=el('img');img.src=qr.createDataURL(4,4);img.alt='Scan this private invitation';q.append(img)}
function clearRoom(){
 $('invite-banner').hidden=true;
 generation++; if(isNative)resetNativeSync(); for(const p of peers.values())closeRTC(p)
 for(const x of outgoing.values()){x.cancelled=true;x.wake?.(false);x.resumeWake?.(null)}for(const x of incoming.values())finishIncoming(x,'Room ended');for(const u of urls)URL.revokeObjectURL(u);
 peers.clear();selection.clear();requests.clear();pendingTrust.clear();joinIdentity=null;pendingGuestId=null;$('waiting-device-id').textContent='';incoming.clear();outgoing.clear();urls.clear();seen.clear();completedIncoming.clear();receivedBytes=0;files=[];
 secret=room=me=identity=material=localProof=null;host=false;textSending=false;resetChat();resetShort();
 if(ws){ws.onclose=null;if(ws.readyState===WebSocket.OPEN)try{ws.send(JSON.stringify({t:'leave'}))}catch{}ws.close();ws=null}
 document.body.classList.remove('in-room');$('inbox-jump').hidden=true;$('room').hidden=true;$('waiting').hidden=true;$('setup').hidden=false;$('transfers').replaceChildren();$('empty').hidden=false;$('text').value='';$('selected-files').replaceChildren();$('files').value='';$('code').value='';$('qr').replaceChildren();$('phrase').textContent='';$('phrase').hidden=true;$('show-code').textContent='Show full invite code';state('Not connected')
}
async function setup(create){
 if(!isSecureContext||!crypto.subtle){notice('HTTPS is required for private pairing.');return}
 const oldCode=$('code').value;
 if(!create&&nativeMode){
  try{
   const u=new URL(oldCode.trim());
   if(u.origin!==nativeBase&&u.hash.startsWith('#join=')&&validId(u.hash.slice(6))){
    const online=u.origin===PUBLIC_BASE;
    if(online||u.protocol==='http:'&&u.port==='8766'&&!u.username&&!u.password){
     $('native-mode-reason').textContent='Switching to the invitation network…';
     try{await nativeCall('mode-set',{mode:online?'online':'join',address:online?null:u.hostname});location.replace('/'+u.hash);return}catch(e){notice(e.message);return}
    }
   }
  }catch{}
 }
 const short=!create?shortCodeOf(oldCode):null,pin=$('pair-pin').value.trim(),rememberJoin=$('remember-join').checked;allowRememberedAuto=$('trust-auto').checked;if(short&&!/^\d{4}$/.test(pin)){$('pair-pin-row').hidden=false;$('pair-pin').focus();notice('Enter the 4-digit PIN from the host.');return}clearRoom();const g=generation;
 try{
  await Promise.race([configReady,sleep(3000)]);if(g!==generation)return;if(short){shortGuest={local:await makeIdentity()}}else{secret=create?randomId():invitation(oldCode);room=await roomFromSecret(secret);material=await keyMaterial(secret);identity=await makeIdentity()}
  if(!create&&rememberJoin){
   try{const device=await getDeviceIdentity();if(g!==generation)return;joinIdentity=device;$('waiting-device-id').textContent='Your device ID: '+device.id.slice(0,12);$('waiting-device-id').title=device.id}catch{if(g===generation)notice('Device ID unavailable; ask host to approve once.')}
  }
  if(g!==generation)return;
  $('setup').hidden=true;$('waiting').hidden=false;state(create?'Creating room…':'Connecting…');$('waiting-title').textContent=create?'Creating room…':'Connecting to host…';$('waiting-detail').textContent=config.lanMode?'Connecting on your private network.':'The free online service may take a minute to wake. Keep this screen open.';
  const socket=new WebSocket((location.protocol==='https:'?'wss:':'ws:')+'//'+location.host+'/ws'+(isNative?'?native='+encodeURIComponent(nativeToken):''));ws=socket;socket.binaryType='arraybuffer';wsQueue=Promise.resolve();
  socket.onopen=()=>socket.send(JSON.stringify(short?{t:'join-short',code:short,pin,pub:shortGuest.local.pub,name:name(),v:4,...(joinIdentity?{devicePub:joinIdentity.pub}:{})}:{t:create?'create':'join',room,name:name(),v:4,...(joinIdentity?{devicePub:joinIdentity.pub}:{})}));
  socket.onmessage=e=>{wsQueue=wsQueue.then(async()=>{if(g===generation){if(typeof e.data==='string')await handleServer(JSON.parse(e.data));else {const frame=new Uint8Array(e.data),from=new TextDecoder().decode(frame.subarray(0,24)),p=peers.get(from);if(p?.key)queueChunk(p,frame.subarray(24),'relay')}}}).catch(err=>notice(err.message||'Connection error'))};
  socket.onerror=()=>notice('Unable to connect to the server.');
  socket.onclose=()=>{if(g===generation){const retry=!create&&!me;const last=!$('notice').hidden?$('notice').textContent:'';clearRoom();if(retry){$('code').value=oldCode;if(validId(oldCode))$('invite-banner').hidden=false;else if(short){$('pair-pin-row').hidden=false;$('pair-pin').value=pin}}notice(last||'Room disconnected. Create or join again.')}};
 }catch(e){clearRoom();notice(e.message)}
}
function peer(id){let p=peers.get(id);if(!p){p={id,name:'Device',queue:Promise.resolve(),signalQueue:[],connected:false,autoAccept:false,maxReceive:MAX_MEMORY,epoch:0,pendingCandidates:new Map(),rtcRetries:0};peers.set(id,p)}return p}
async function announce(p){if(p.announced||!me||!identity)return;p.announced=true;localProof??=await proof(material.hmac,room,me,identity.pub);send('key',p.id,{pub:identity.pub,proof:localProof,maxReceive:MAX_RECEIVE,rtc:!!window.RTCPeerConnection})}
async function handleServer(d){
 switch(d.t){
 case 'welcome':
  me=d.id;host=d.host;if(shortGuest){if(!secret||!material||!identity){clearRoom();notice('Pairing was not verified.');return}shortGuest=null;$('pair-confirm').hidden=true;$('pair-confirm').replaceChildren()}$('setup').hidden=true;$('waiting').hidden=true;$('room').hidden=false;document.body.classList.add('in-room');$('inbox-jump').hidden=false;$('invite').hidden=!host;state('Private room',true);if(host){renderInvite();requestShortCode()}renderPeers();break;
 case 'pending':$('waiting-title').textContent='Waiting for approval…';$('waiting-detail').textContent='The room host needs to approve your device.';pendingGuestId=d.id;if(shortGuest&&d.short){Object.assign(shortGuest,{id:d.id,room:d.room,host:d.hostId});state('Compare verification number');}else state('Awaiting host approval');break;
 case 'short-code':displayShortCode(d.code,d.pin,d.expiresIn);break;
 case 'short-key':await handleShortKey(d);break;
 case 'error':notice(d.message);break;
 case 'ended':clearRoom();notice('Room ended or invitation declined.');break;
 case 'request':if(host){if(d.short){await handleShortRequest(d);await startTrustCheck(d)}else{requests.set(d.id,d.name);renderRequests();await startTrustCheck(d)}}break;
 case 'trust-challenge':await onTrustChallenge(d);break;
 case 'trust-proof':if(isNative&&host)await onTrustProof(d);break;
 case 'pending-gone':requests.delete(d.id);shortHosts.delete(d.id);pendingTrust.delete(d.id);renderRequests();break;
 case 'roster':{
  const ids=new Set(d.peers.map(x=>x.id));
  for(const [id,p] of peers)if(!ids.has(id)){closeRTC(p);peers.delete(id);selection.delete(id);for(const x of outgoing.values())if(x.peer===id){x.cancelled=true;x.cancelReason='Device disconnected';x.wake?.(false);x.resumeWake?.(null);x.set('Device disconnected')}for(const x of incoming.values())if(x.peer===id&&!x.done)finishIncoming(x,'Device disconnected')}
  for(const item of d.peers)if(item.id!==me){const p=peer(item.id);p.name=item.name;p.host=item.host;if(requests.has(item.id))requests.delete(item.id);await announce(p)}
  renderRequests();renderPeers();break;
 }
 case 'key':{
  const p=peer(d.from);if(p.key)return;const k=d.payload;
  p.key=await peerKey(identity,material,room,me,p.id,k.pub,k.proof);p.maxReceive=Number.isSafeInteger(k.maxReceive)?Math.max(0,Math.min(MAX_DIRECT,k.maxReceive)):MAX_MEMORY;p.supportsRTC=k.rtc===true;if([...peers.values()].filter(x=>x.key).length===1)selection.add(p.id);await announce(p);renderPeers();await startRTC(p,'local');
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
 if(ctx){row.append(el('p','Match this number with the joining computer.'),el('p',ctx.sas,'pair-code'));const yes=button(ctx.sent?'Waiting for verification…':'Codes match — approve',()=>approveShort(ctx),'primary');yes.disabled=ctx.sent;row.append(yes);
  const trust=pendingTrust.get(id);if(trust?.verified){const label=el('small','Verified device ID · '+trust.id.slice(0,12));label.title=trust.id;row.append(label);if(!trust.trusted){const remember=button('Codes match — approve & remember',()=>approveShort(ctx,true),'secondary');remember.disabled=ctx.sent;row.append(remember)}}
 }
 else {
  const trust=pendingTrust.get(id);
  if(trust?.verified){const label=el('small',(trust.trusted?'Remembered device':'Verified device ID')+' · '+trust.id.slice(0,12));label.title=trust.id;row.append(label)}
  else if(trust)row.append(el('small',trust.invalid?'Device ID proof failed. Approve only if you know this device.':'Verifying device ID…'));
  row.append(button('Approve',()=>approveRequest(id),'primary'));
  if(trust?.verified&&!trust.trusted)row.append(button('Approve & remember',()=>rememberAndApprove(id),'secondary'));
 }
 row.append(button('Decline',()=>{send('deny',id);requests.delete(id);shortHosts.delete(id);pendingTrust.delete(id);renderRequests()}));e.append(row)
}}
function renderPeers(){const list=$('peer-list'),targets=$('recipient-list');list.replaceChildren();targets.replaceChildren();$('count').textContent=peers.size+1;
 const own=el('div',undefined,'peer');own.append(el('span','YOU','avatar'),el('div',name()+(host?' • Host':''),'peer-info'));list.append(own);
 for(const p of peers.values()){const row=el('div',undefined,'peer'),details=el('div',undefined,'peer-info');const network=networkOf(p);details.append(el('b',p.name),el('small',network.label,'route-label route-'+network.kind));
 if(network.kind==='direct'||network.kind==='unknown'){details.append(el('small','Server bypassed · LAN not confirmed','muted'))}
 if(network.kind==='local')details.append(el('small','Private-network route · server bypassed','muted'));
 if(p.autoAccept){let line=el('small','Auto-accept on (this room)');line.className='trust-label';details.append(line,button('Revoke auto-accept',()=>{p.autoAccept=false;renderPeers();notice('Auto-accept turned off for '+p.name)},'linkbtn'))}
 row.append(el('span',p.name.slice(0,2).toUpperCase(),'avatar'),details);if(p.key&&p.supportsRTC&&!directReady(p)){details.append(button('Retry direct',()=>{p.rtcRetries=0;if(me<p.id)startRTC(p,config.stun?'online':'local',true).catch(()=>{});else signal(p,{reconnect:true,epoch:p.epoch});notice('Trying direct connection again…')},'linkbtn'))}if(host)row.append(button('Remove',()=>send('kick',p.id),'linkbtn'));list.append(row);
 const label=el('label',undefined,'recipient'),c=el('input');c.type='checkbox';c.checked=selection.has(p.id);c.disabled=!p.key;c.onchange=()=>{if(c.checked)selection.add(p.id);else selection.delete(p.id);enable()};label.append(c,el('span',p.name));targets.append(label)}
 if(!peers.size)targets.append(el('small','Invite another device first.'));enable();updateRoomMode();refreshChatTargets();
}
function enable(){$('send-text').disabled=textSending||!selected().length;$('send-clipboard').disabled=textSending||!selected().length;$('send-files').disabled=!selected().length||!files.length}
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
function queuePacket(p,encoded,route){const g=generation;p.queue=p.queue.then(async()=>{if(g!==generation||peers.get(p.id)!==p)return;const m=await unpack(p.key,room,p.id,me,encoded);if(g===generation)await handlePacket(p,m,route)}).catch(()=>{if(g===generation)notice('Rejected an invalid or corrupted message.')})}
function queueChunk(p,encoded,route){const g=generation;p.queue=p.queue.then(async()=>{if(g!==generation||peers.get(p.id)!==p)return;const m=await unpackChunk(p.key,room,p.id,me,encoded);if(g===generation)await handleChunk(p,m,route)}).catch(()=>{if(g===generation)notice('Rejected an invalid or corrupted file chunk.')})}
async function binaryPacket(p,x,seq,data,prepared=null){
 if(x.cancelled)throw Error('Cancelled');
 const encoded=prepared||await packChunk(p.key,room,me,p.id,x.id,seq,data);
 if(x.cancelled)throw Error('Cancelled');
 if(x.route==='direct'){
  const dc=p.dc;if(!directReady(p))throw Error('Direct connection closed. Retry transfer.');
  if(dc.bufferedAmount>2*1024*1024){x.set('Waiting for direct connection buffer…');await drainChannel(dc,x)}
  if(x.cancelled||dc.readyState!=='open')throw Error('Connection closed or transfer cancelled');
  dc.send(encoded);
 }else{
  if(ws?.readyState!==WebSocket.OPEN)throw Error('Relay disconnected');
  const start=Date.now();while(ws.bufferedAmount>1024*1024){if(x.cancelled||ws.readyState!==WebSocket.OPEN||Date.now()-start>30000)throw Error('Relay stalled or cancelled');await new Promise(r=>setTimeout(r,15))}
  const prefix=new TextEncoder().encode(p.id),frame=new Uint8Array(prefix.length+encoded.length);frame.set(prefix);frame.set(encoded,prefix.length);ws.send(frame);
 }
}
function drainChannel(dc,x){return new Promise((resolve,reject)=>{
 dc.bufferedAmountLowThreshold=512*1024;
 let timer=null,poll=null,finished=false;
 const finish=err=>{if(finished)return;finished=true;clearTimeout(timer);clearInterval(poll);dc.removeEventListener('bufferedamountlow',ready);dc.removeEventListener('close',closed);err?reject(err):resolve()};
 const ready=()=>finish();const closed=()=>finish(Error('Direct channel closed'));
 dc.addEventListener('bufferedamountlow',ready);dc.addEventListener('close',closed);
 timer=setTimeout(()=>finish(Error('Direct channel stalled')),15000);
 poll=setInterval(()=>{if(x.cancelled||dc.readyState!=='open')closed();else if(dc.bufferedAmount<=dc.bufferedAmountLowThreshold)ready()},150);
 if(dc.bufferedAmount<=dc.bufferedAmountLowThreshold)ready();
})}
async function packet(p,m,route){
 if(!p.key)throw Error('Device not verified');const encoded=await pack(p.key,room,me,p.id,m);
 if(route==='direct'&&!directReady(p))throw Error('Direct connection closed. Retry transfer.');
 if((route==='direct'||!route)&&directReady(p)){
  const start=Date.now();while(p.dc.bufferedAmount>1024*1024){await new Promise(r=>setTimeout(r,20));if(Date.now()-start>15000||p.dc.readyState!=='open')throw Error('Direct connection stalled')}
  p.dc.send(encoded);return 'direct';
 }
 if(ws?.readyState!==WebSocket.OPEN)throw Error('Connection closed');
 const start=Date.now();while(ws.bufferedAmount>1024*1024){await new Promise(r=>setTimeout(r,20));if(Date.now()-start>15000||ws.readyState!==WebSocket.OPEN)throw Error('Relay stalled')}
 send('relay',p.id,encoded);return 'relay';
}
function transferCard(title,subtitle){if($('transfers').children.length>=MAX_INBOX){const first=$('transfers').lastElementChild;if(first?.dataset.done==='1'){first.dispose?.();first.remove()}else throw Error('Inbox full; restart the room.')}
 $('empty').hidden=true;const card=el('div',undefined,'transfer'),head=el('h3',title),desc=el('small',subtitle),status=el('p'),actions=el('div');card.append(head,desc,status,actions);$('transfers').prepend(card);return {card,status,actions,subTitle:desc,set:s=>status.textContent=s};
}
function idFor(p,id){return p.id+':'+id}
function validId(id){return typeof id==='string'&&/^[A-Za-z0-9_-]{22}$/.test(id)}
async function sendText(clipboard=false){
 const text=$('text').value;if(textSending)return;if(!text.trim()){if(clipboard===true){$('text').focus();return notice('Paste clipboard or type the text first, then send it as clipboard.')}return notice('Enter some text first.');}
 const targets=selected();if(!targets.length)return notice('Select recipients.');
 const g=generation;textSending=true;enable();
 const sent=await sendTextPayload(text,targets,clipboard===true);
 if(g!==generation)return;textSending=false;if(sent.every(Boolean)&&$('text').value===text)$('text').value='';else if(sent.some(Boolean)&&!sent.every(Boolean))notice('Sent to some recipients. Draft kept for the others.');enable();
}
async function sendTextPayload(text,targets,clipboard){

 return Promise.all(targets.map(async p=>{let x,id;try{x=transferCard((clipboard?'Clipboard → ':'Text → ')+p.name,'Encrypted message');id=randomId();x.peer=p.id;x.id=id;x.done=false;outgoing.set(idFor(p,id),x);x.set('Sending…');await chatPacket(p,{t:'text',id,text,...(clipboard?{clipboard:true}:{})});setTimeout(()=>{if(!x.done){x.done=true;x.set('Delivery not confirmed');x.card.dataset.done='1';outgoing.delete(idFor(p,id))}},15000);return true}catch(e){if(x){x.done=true;x.set('Send failed');x.card.dataset.done='1';if(id)outgoing.delete(idFor(p,id))}notice(e.message);return false}}));
}
function markSeen(p,id){const key=idFor(p,id);if(seen.has(key))return false;seen.set(key,true);if(seen.size>1000)seen.delete(seen.keys().next().value);return true}
function addFileList(arr){for(const f of arr)if(files.length<20)files.push(f);renderFiles()}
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
async function preferDirect(p,f){
 if(directReady(p))return true;
 if(!p.supportsRTC)return false;
 const start=p.directAttemptAt||performance.now(),max=f.size>MAX_RELAY?22000:13000;
 while(performance.now()-start<max){if(directReady(p))return true;if(!peers.has(p.id))return false;await new Promise(r=>setTimeout(r,100))}
 return directReady(p);
}
async function offerFile(p,f){
 let route=await preferDirect(p,f)?'direct':'relay';
 if(peers.get(p.id)!==p)throw Error('Device disconnected');
 const limit=route==='direct'?Math.min(MAX_DIRECT,p.maxReceive):Math.min(config.relayFileLimit,MAX_RELAY,p.maxReceive);
 const x=transferCard(f.name+' → '+p.name,bytes(f.size)+' • '+routeLabel(p,route));showInbox();
 if(f.size>limit){x.set('File too large for '+route+' or receiver. Max '+bytes(limit));x.card.dataset.done='1';return}
 const id=randomId(),k=idFor(p,id);Object.assign(x,{peer:p.id,id,route,file:f,size:f.size,ack:-2,sent:-1,cancelled:false,retries:0});
 outgoing.set(k,x);const progress=el('progress');progress.max=f.size||1;progress.value=0;x.card.append(progress);x.progress=progress;
 x.set('Waiting for acceptance');
 x.actions.append(button('Cancel',()=>{x.cancelled=true;x.cancelReason='Cancelled';x.wake?.(false);x.resumeWake?.(null);packet(p,{t:'cancel',id}).catch(()=>{});x.set('Cancelled')},'danger'));
 try{
  await packet(p,{t:'offer',id,name:f.name.slice(0,180),size:f.size,route},route);
  await waitAck(x,-1);x.started=performance.now();x.lastAckAt=x.started;x.set('Transferring…');
  const total=Math.ceil(f.size/CHUNK);let seq=0,done=false;
  while(!done){
   try{
    while(seq<total){
     if(x.cancelled)throw Error(x.cancelReason||'Cancelled');
     const windowSize=x.route==='direct'?WINDOW_DIRECT:WINDOW_RELAY;
     if(seq-(x.ack+1)>=windowSize)await waitAck(x,Math.min(seq-1,seq-windowSize+ACK_EVERY-1));
     if(x.route==='direct'){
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
  progress.value=f.size||1;const elapsed=Math.max((performance.now()-x.started)/1000,.001);x.set('Delivered ✓ · '+bytes(f.size/elapsed)+'/s avg'+(x.retries?' · recovered':''));
 }catch(e){x.set(e.message);packet(p,{t:'cancel',id}).catch(()=>{});if(!x.cancelled&&peers.get(p.id)===p)x.card.dataset.retry='true'}
 finally{x.done=true;x.card.dataset.done='1';x.actions.replaceChildren();outgoing.delete(k);if(x.card.dataset.retry==='true')x.actions.append(button('Retry file',()=>{x.actions.replaceChildren();offerFile(p,f).catch(e=>notice(e.message))},'secondary'))}
}
async function sendFiles(){const targets=selected(),chosen=files.slice();if(!targets.length||!chosen.length)return notice('Select files and recipients');$('send-files').disabled=true;files=[];renderFiles();await Promise.all(targets.map(async p=>{for(const f of chosen)try{await offerFile(p,f)}catch(e){notice(e.message)}}));enable()}
function finishIncoming(x,status){
 if(x.done)return;x.done=true;x.card.dataset.done='1';x.set(status);x.actions.replaceChildren();
 if(x.reserved){receivedBytes=Math.max(0,receivedBytes-x.size);x.reserved=false}
 if(x.writer){const writer=x.writer;x.writer=null;writer.abort().catch(()=>{})}
 x.parts=[];incoming.delete(x.key);
}
async function acceptFile(p,x,always=false,toDisk=false){
 if(x.accepted||x.accepting||x.done)return;
 if(!toDisk&&receivedBytes+x.size>MAX_MEMORY){x.set('Memory limit reached. Discard a completed file or choose Save to disk.');if(always)p.autoAccept=false;renderPeers();return}
 if(toDisk&&!CAN_SAVE){x.set('Direct-to-disk saving is not supported in this browser.');return}
 x.accepting=true;
 if(toDisk){
  try{
   const handle=await window.showSaveFilePicker({suggestedName:x.name});
   const writer=await handle.createWritable();
   if(x.done){await writer.abort();return}
   x.writer=writer;
  }catch(e){x.accepting=false;if(!x.done)x.set(e.name==='AbortError'?'Save cancelled. Accept or decline.':'Cannot open destination. Choose another location.');return}
 }
 if(x.done){x.accepting=false;return}
 if(always){p.autoAccept=true;renderPeers()}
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
 case 'chat':{
  if(typeof m.text!=='string'||!m.text.trim()||m.text.length>CHAT_TEXT_MAX||!['all','direct'].includes(m.scope))return;
  if(markSeen(p,m.id))addChat({id:m.id,target:m.scope==='all'?'all':p.id,text:m.text,name:p.name,own:false,time:Date.now()});
  await chatPacket(p,{t:'chat_received',id:m.id}).catch(()=>{});break;
 }
 case 'chat_received':{
  const item=chatHistory.find(x=>x.own&&x.id===m.id&&x.recipients.includes(p.id));
  if(item){item.acked.add(p.id);if(chatVisible())renderChat()}break;
 }
 case 'chat_typing':{
  if(!['all','direct'].includes(m.scope))return;
  chatTyping.set(p.id,{name:p.name,target:m.scope==='all'?'all':p.id,until:Date.now()+3500});
  if(chatVisible())chatStatus();break;
 }
 case 'text':{
  if(typeof m.text!=='string'||m.text.length>16000||!markSeen(p,m.id))return;
  const x=transferCard((m.clipboard===true?'Clipboard from ':'Text from ')+p.name,'Encrypted message');x.card.insertBefore(el('pre',m.text),x.actions);x.set('Received');x.actions.append(button('Copy',()=>copy(m.text)));
  try{const url=new URL(m.text.trim());if(['https:','http:'].includes(url.protocol)){const a=el('a','Open link ↗');a.href=url.href;a.target='_blank';a.rel='noopener noreferrer';x.actions.append(a)}}catch{}
  if(isNative&&m.clipboard===true&&nativeReceivePeers.has(p.id)&&selection.has(p.id)){
   try{const result=await nativeCall('receive',{text:m.text});x.set(result.copied?'Copied to Windows clipboard ✓':'Received · auto-copy skipped. Tap Copy if intended.')}catch{x.set('Received · Windows clipboard busy. Tap Copy.')}
  }
  x.card.dataset.done='1';notice('New text received from '+p.name+'. Open Inbox.');showInbox();await packet(p,{t:'received',id:m.id});break;
 }
 case 'received':if(out&&!out.file){out.done=true;out.set('Delivered ✓');out.card.dataset.done='1';outgoing.delete(key)}break;
 case 'offer':{
  if(inc||!markSeen(p,m.id)||typeof m.name!=='string'||!Number.isSafeInteger(m.size)||m.size<0||!['direct','relay'].includes(m.route)||m.route!==route||m.size>(m.route==='direct'?MAX_RECEIVE:Math.min(MAX_RELAY,config.relayFileLimit))){await packet(p,{t:'decline',id:m.id});return}
  if(incoming.size>=12)return packet(p,{t:'decline',id:m.id});
  const safeName=m.name.replace(/[\\/\x00-\x1f]/g,'_').slice(0,180)||'download';
  const x=transferCard(safeName+' ← '+p.name,bytes(m.size)+' • '+routeLabel(p,m.route));
  Object.assign(x,{peer:p.id,key,id:m.id,size:m.size,name:safeName,route:m.route,parts:[],offset:0,seq:0,accepted:false});incoming.set(key,x);
  x.set('Accept this file?');notice(p.name+' wants to send a file. Open Inbox.');showInbox();
  const memoryAvailable=receivedBytes+x.size<=MAX_MEMORY;
  if(memoryAvailable){
   x.actions.append(button('Accept once',()=>acceptFile(p,x,false,false),'primary'),
      button('Always accept',()=>acceptFile(p,x,true,false),'secondary'));
   const hint=el('small','Always accept allows this device to send files for this room only. You can revoke it in Devices.');x.card.append(hint);
  }
  if(CAN_SAVE)x.actions.append(button(x.size>MAX_MEMORY?'Save & accept':'Save to disk',()=>acceptFile(p,x,false,true),memoryAvailable?'secondary':'primary'));
  x.actions.append(button('Decline',()=>{finishIncoming(x,'Declined');packet(p,{t:'decline',id:x.id}).catch(()=>{})},'linkbtn'));
  if(!memoryAvailable)x.set(CAN_SAVE?'Choose where to save this file.':'Receiver memory is full; decline or discard completed files.');
  if(p.autoAccept&&memoryAvailable){x.set('Automatically accepted for this room');await acceptFile(p,x,false,false)}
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
   const discard=()=>{if(urls.delete(url)){URL.revokeObjectURL(url);if(inc.reserved){receivedBytes=Math.max(0,receivedBytes-inc.size);inc.reserved=false}}inc.actions.replaceChildren();inc.set('File discarded')};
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
$('code').addEventListener('input',()=>{$('pair-pin-row').hidden=!shortCodeOf($('code').value);if($('pair-pin-row').hidden)$('pair-pin').value=''});
$('pair-pin').addEventListener('input',()=>{$('pair-pin').value=$('pair-pin').value.replace(/[^0-9]/g,'').slice(0,4)});
for(const id of ['code','pair-pin'])$(id).addEventListener('keydown',e=>{if(e.key==='Enter'&&!e.isComposing){e.preventDefault();setup(false)}});
$('inbox-jump').onclick=()=>{if(window.DropBridgeLayout)showInbox();else $('transfers').scrollIntoView({behavior:'smooth',block:'start'})};$('create').onclick=()=>setup(true);$('join').onclick=()=>setup(false);$('cancel-join').onclick=clearRoom;$('leave').onclick=clearRoom;
$('short-pair-generate').onclick=requestShortCode;$('copy-invite').onclick=()=>copy(inviteLink());$('copy-code').onclick=()=>copy(secret);$('show-code').onclick=()=>{const p=$('phrase');p.hidden=!p.hidden;p.textContent=p.hidden?'':secret;$('show-code').textContent=p.hidden?'Show full invite code':'Hide full invite code'};
$('all').onclick=()=>{for(const p of peers.values())if(p.key)selection.add(p.id);renderPeers()};$('none').onclick=()=>{selection.clear();renderPeers()};
$('send-text').onclick=()=>sendText(false);$('send-clipboard').onclick=()=>sendText(true);$('send-files').onclick=sendFiles;
$('text').addEventListener('keydown',e=>{if(e.key==='Enter'&&!e.shiftKey&&!e.isComposing&&e.keyCode!==229){e.preventDefault();sendText()}});
$('chat-open').onclick=openChat;$('chat-back').onclick=closeChat;$('chat-send').onclick=sendChat;
$('chat-input').maxLength=CHAT_TEXT_MAX;$('chat-input').addEventListener('input',typingChat);
$('chat-input').addEventListener('keydown',e=>{if(e.key==='Enter'&&!e.shiftKey&&!e.isComposing&&e.keyCode!==229){e.preventDefault();sendChat()}});
$('chat-target').onchange=()=>{chatTarget=$('chat-target').value;chatUnread.delete(chatTarget);refreshChatTargets();renderChat(true)};
document.addEventListener('keydown',e=>{if(e.key==='Escape'&&chatVisible())closeChat()});
setInterval(()=>{for(const [id,x] of chatTyping)if(x.until<=Date.now())chatTyping.delete(id);if(chatVisible())chatStatus()},1000);

$('paste').onclick=async()=>{try{$('text').value=(isNative?(await nativeCall('paste')).text:await navigator.clipboard.readText()).slice(0,16000)}catch{$('text').focus();notice('Clipboard permission unavailable. Press paste in the text box.')}};
$('dropzone').onclick=e=>{if(e.target!==$('files'))$('files').click()};$('dropzone').onkeydown=e=>{if(e.key==='Enter'||e.key===' '){e.preventDefault();$('files').click()}};$('files').onchange=()=>{addFileList($('files').files);$('files').value=''};
$('dropzone').ondragover=e=>{e.preventDefault();$('dropzone').classList.add('drag')};$('dropzone').ondragleave=()=>$('dropzone').classList.remove('drag');$('dropzone').ondrop=e=>{e.preventDefault();$('dropzone').classList.remove('drag');addFileList(e.dataTransfer.files)};
$('device').value=name();
const capHint=$('direct-limit');if(capHint)capHint.textContent='Up to '+bytes(MAX_RECEIVE)+' direct · '+bytes(Math.min(MAX_RELAY,config.relayFileLimit))+' relay';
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
consumeInvite();window.addEventListener('hashchange',consumeInvite);
setInterval(()=>{for(const p of peers.values())if(p.key)inspectNetwork(p)},2500);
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
 $('invite-remember').checked=$('remember-join').checked;
 if(!$('remember-join').checked){$('join-device-id').textContent='';return}
 try{const d=await getDeviceIdentity();if($('remember-join').checked){$('join-device-id').textContent='Your device ID: '+d.id.slice(0,12);$('join-device-id').title=d.id}}catch{$('remember-join').checked=false;$('invite-remember').checked=false;notice('Persistent device ID unavailable in this browser.')}
});
if(isNative){
 $('native-identity').hidden=false;$('native-room-trust').hidden=false;
 $('native-mode').textContent=nativeMode==='online'||nativeBase.startsWith('https://')?'Online · local direct preferred, online fallback':'Local LAN · '+nativeBase+' · no internet required';
 if(nativeMode){
  const modeSelect=$('native-mode-select');
  const modeFields=()=>{$('native-adapter-row').hidden=modeSelect.value!=='host';$('native-address-row').hidden=modeSelect.value!=='join'};
  nativeCall('mode-info').then(info=>{
   $('native-mode-controls').hidden=false;
   modeSelect.value=info.preference||info.mode;
   $('native-mode-reason').textContent=info.reason;
   const select=$('native-adapter');select.replaceChildren();
   for(const adapter of info.adapters){const option=el('option',adapter.name+' · '+adapter.address);option.value=adapter.address;select.append(option)}
   if(info.address&&info.mode==='host')select.value=info.address;
   if(info.mode==='join')$('native-address').value=info.address;
   modeFields();
  }).catch(()=>{});
  modeSelect.onchange=modeFields;
  $('native-mode-apply').onclick=async()=>{
   const button=$('native-mode-apply');button.disabled=true;$('create').disabled=true;$('join').disabled=true;
   $('native-mode-reason').textContent=modeSelect.value==='auto'?'Checking best available connection…':'Changing connection…';
   try{
    await nativeCall('mode-set',{mode:modeSelect.value,address:modeSelect.value==='host'?$('native-adapter').value:modeSelect.value==='join'?$('native-address').value.trim():null});
    const code=$('code').value.trim();
    location.replace('/'+(validId(code)?'#join='+code:''));
   }catch(e){$('native-mode-reason').textContent=e.message;button.disabled=false;$('create').disabled=false;$('join').disabled=false}
  };
 }

 getDeviceIdentity().then(d=>{$('native-device-id').textContent=d.id.slice(0,12);$('native-device-id').title=d.id}).catch(()=>{$('native-device-id').textContent='Unavailable'});
 renderTrustList();
 $('native-clipboard').hidden=false;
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
const configReady=fetch('/config').then(r=>r.json()).then(c=>{config=c;if(capHint)capHint.textContent='Up to '+bytes(MAX_RECEIVE)+' direct · '+bytes(Math.min(MAX_RELAY,config.relayFileLimit))+' relay'}).catch(()=>{});
