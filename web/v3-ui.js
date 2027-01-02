// Shared web / Windows UI. Browser directory handles stay in IndexedDB, never
// send paths to the server. Native destinations are selected by the OS dialog.
export function initV3({isNative,nativeSave,nativeCall,notice,getLan,setLan,setConnection,getConnection}) {
 const $=id=>document.getElementById(id);
 const show=d=>{if(!d.open)d.showModal()};
 const close=d=>{if(d.open)d.close()};
 const dialog=$('save-location-dialog'),guide=$('feature-guide-dialog');
 let mode='ask',directory=null,guideData=null;
 const db=()=>new Promise((resolve,reject)=>{
  const r=indexedDB.open('dropbridge-save-location',1);
  r.onupgradeneeded=()=>r.result.createObjectStore('settings');
  r.onsuccess=()=>resolve(r.result);r.onerror=()=>reject(r.error);
 });
 async function dbValue(value,write=false){
  const d=await db();return new Promise((resolve,reject)=>{
   const tx=d.transaction('settings',write?'readwrite':'readonly'),store=tx.objectStore('settings');
   const req=write?(value?store.put(value,'directory'):store.delete('directory')):store.get('directory');
   let result;req.onsuccess=()=>{result=req.result};tx.oncomplete=()=>{d.close();resolve(result)};
   tx.onerror=()=>{d.close();reject(tx.error)};
  });
 }
 function renderLocation(){
  $('save-ask').checked=mode==='ask';$('save-custom').checked=mode==='custom';
  $('save-folder-label').textContent=mode==='custom'?(isNative?directory||'Selected folder':directory?.name||'Selected folder'):'Ask when saving each file.';
  $('save-custom').disabled=!isNative&&typeof window.showDirectoryPicker!=='function';
  $('save-pick-folder').disabled=$('save-custom').disabled;
  $('save-browser-note').textContent=isNative?'Files are saved on this computer. Existing files are not overwritten in a custom folder.':
   'Browser support varies. If a picker is unavailable, your browser download settings control the location.';
 }
 async function loadLocation(){
  try{if(isNative){const s=await nativeCall('save-location-info');mode=s.mode;directory=s.folder}
   else{directory=await dbValue();mode=directory?'custom':'ask'}}catch{mode='ask';directory=null}
  renderLocation();
 }
 $('save-location-open').onclick=async()=>{await loadLocation();show(dialog)};
 $('save-location-close').onclick=()=>close(dialog);
 $('save-ask').onchange=async()=>{
  try{if(isNative)await nativeCall('save-location-ask');else await dbValue(null,true);
   mode='ask';directory=null;renderLocation()}catch(e){notice(e.message);await loadLocation()}
 };
 async function pickFolder(){
  try{
   if(isNative){const r=await nativeCall('save-location-folder');mode=r.mode;directory=r.folder}
   else {const picked=await window.showDirectoryPicker({mode:'readwrite'});await dbValue(picked,true);directory=picked;mode='custom'}
   renderLocation();
  }catch(e){if(e.name!=='AbortError')notice('Could not select folder: '+e.message);renderLocation()}
 }
 $('save-custom').onchange=pickFolder;$('save-pick-folder').onclick=pickFolder;
 function safeName(n){return String(n||'download').replace(/[\\/:*?"<>|\x00-\x1f]/g,'_').replace(/^\.+/,'_').slice(0,180)||'download'}
 async function nativeWriter(name,size){
  const {token}=await nativeCall('save-location-begin',{name:safeName(name),size});
  const buffer=new Uint8Array(1024*1024);let used=0,ended=false;
  async function flush(){
   if(!used)return;
   const r=await fetch('/native/save-chunk/'+encodeURIComponent(token),{method:'POST',headers:{'X-DropBridge-Native':document.querySelector('meta[name="dropbridge-native-token"]').content},body:buffer.slice(0,used)});
   if(!r.ok)throw Error('Could not write the selected file');used=0;
  }
  return {
   async write(data){if(ended)throw Error('Save closed');let at=0;while(at<data.length){const n=Math.min(buffer.length-used,data.length-at);buffer.set(data.subarray(at,at+n),used);used+=n;at+=n;if(used===buffer.length)await flush()}},
   async close(){if(ended)return;try{await flush();await nativeCall('save-location-end',{token});ended=true}catch(e){await this.abort();throw e}},
   async abort(){if(ended)return;ended=true;await nativeCall('save-location-abort',{token}).catch(()=>{})}
  };
 }
 async function writer(name,size){
  if(isNative&&nativeSave)return nativeWriter(name,size);
  if(!isNative&&mode==='custom'&&directory){
   if(await directory.requestPermission({mode:'readwrite'})!=='granted')throw Error('Folder permission was denied');
   // Serialize same-origin folder writers across tabs. The lock is held until
   // close/abort, not just until the filename lookup. Other applications are
   // outside Web Locks; the File System Access API has no atomic create-new.
   if(!navigator.locks)throw Error('Safe folder coordination is unavailable in this browser');
   let resolve,reject;
   const ready=new Promise((a,b)=>{resolve=a;reject=b});
   navigator.locks.request('dropbridge-custom-folder-writer-v1',{mode:'exclusive'},async()=>{
    const safe=safeName(name),dot=safe.lastIndexOf('.'),stem=dot>0?safe.slice(0,dot):safe,ext=dot>0?safe.slice(dot):'';
    let candidate=safe,exists=true;
    for(let i=0;i<1000;i++){
     try{await directory.getFileHandle(candidate);candidate=stem+' ('+(i+1)+')'+ext}
     catch(e){if(e.name!=='NotFoundError')throw e;exists=false;break}
    }
    if(exists)throw Error('Too many files with the same name');
    const handle=await directory.getFileHandle(candidate,{create:true});
    const stream=await handle.createWritable({mode:'exclusive'});
    let release;const finished=new Promise(r=>{release=r});
    resolve({
     write:data=>stream.write(data),
     async close(){try{return await stream.close()}finally{release()}},
     async abort(){try{return await stream.abort()}finally{release()}}
    });
    await finished;
   }).catch(reject);
   return await ready;
  }
  if(typeof window.showSaveFilePicker!=='function'||!isSecureContext)throw Error('File picker unavailable');
  const handle=await window.showSaveFilePicker({suggestedName:safeName(name)});return await handle.createWritable();
 }
 async function saveBlob(blob,name){
  if(isNative&&!nativeSave)return false; // Use the browser's normal download fallback.
  if(!isNative&&mode!=='custom'&&(typeof window.showSaveFilePicker!=='function'||!isSecureContext))return false;
  let out;
  try{
   out=await writer(name,blob.size);
   const stream=blob.stream().getReader();
   try{for(;;){const {value,done}=await stream.read();if(done)break;await out.write(value)}}finally{stream.releaseLock()}
   await out.close();notice('File saved.');return true;
  }catch(e){if(out)await out.abort().catch(()=>{});if(e.name!=='AbortError')notice('Could not save: '+e.message);return true}
 }
 async function loadGuide(){
  if(!guideData){const r=await fetch('/assets/guide-content.json');if(!r.ok)throw Error('Guide unavailable');guideData=await r.json()}
  const select=$('guide-language');
  if(!select.options.length)for(const [key,v] of Object.entries(guideData)){const opt=document.createElement('option');opt.value=key;opt.textContent=v.label;select.append(opt)}
  let lang='hinglish';try{lang=localStorage.getItem('dropbridge-guide-language')||lang}catch{}
  select.value=guideData[lang]?lang:'hinglish';renderGuide();
 }
 function renderGuide(){
  const lang=$('guide-language').value,v=guideData[lang];if(!v)return;
  $('guide-title').textContent=v.title;$('guide-intro').textContent=v.intro;
  const list=$('guide-topics');list.replaceChildren();
  for(const [title,body] of v.topics){const details=document.createElement('details'),s=document.createElement('summary'),p=document.createElement('p');s.textContent=title;p.textContent=body;details.append(s,p);list.append(details)}
  list.dir=lang==='ar'?'rtl':'ltr';
  try{localStorage.setItem('dropbridge-guide-language',lang)}catch{}
 }
 $('guide-open').onclick=async()=>{try{await loadGuide();show(guide)}catch{notice('Guide could not be loaded.')}};
 $('guide-close').onclick=()=>close(guide);$('guide-language').onchange=renderGuide;
 // Connection mode changes are explicit and never interrupt an active room.
 let connectionMode=getConnection(),connectionBusy=false;
 const choice=$('connection-choice');
 function updateLan(){
  choice.value=connectionMode;
  $('lan-apply').textContent=connectionMode==='host'||connectionMode==='lan'?'Switch to Auto':'Use LAN';
 }
 function setConnectionDisplay(value){connectionMode=value;updateLan()}
 async function changeConnection(value){
  if(connectionBusy)return;
  connectionBusy=true;choice.disabled=true;$('lan-apply').disabled=true;
  try{await setConnection(value);setConnectionDisplay(value)}
  catch(e){notice('Could not change connection: '+e.message);updateLan()}
  finally{connectionBusy=false;choice.disabled=false;$('lan-apply').disabled=false}
 }
 for(const option of [...choice.options])if(isNative?option.value==='lan':option.value==='host'||option.value==='join')option.remove();
 choice.onchange=()=>changeConnection(choice.value);
 $('lan-apply').onclick=()=>changeConnection(connectionMode==='host'||connectionMode==='lan'?'auto':isNative?'host':'lan');
 updateLan();loadLocation();
 return {writer,saveBlob,updateLan,setConnectionDisplay};
}
