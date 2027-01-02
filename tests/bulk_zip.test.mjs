import test from 'node:test';
import assert from 'node:assert/strict';
import {makeReceivedZip,uniqueZipName} from '../web/bulk_zip.js';
import {spawnSync} from 'node:child_process';
import {writeFileSync,mkdtempSync,rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
test('ZIP verifies CRC, preserves all bytes, names and duplicate files', async()=>{
 const inputs=[
  {name:'same.jpg',blob:new Blob([Uint8Array.of(1,2,3,0,255)])},
  {name:'SAME.jpg',blob:new Blob(['other'])},
  {name:'../विडियो.mp4',blob:new Blob([new Uint8Array(2*1024*1024+7).fill(201)])},
  {name:'CON',blob:new Blob([])}
 ];
 const dir=mkdtempSync(join(tmpdir(),'dropbridge-zip-'));
 try{
  const zip=await makeReceivedZip(inputs);const path=join(dir,'received.zip');writeFileSync(path,new Uint8Array(await zip.arrayBuffer()));
  const candidates=process.env.PYTHON?[process.env.PYTHON]:process.platform==='win32'?['python','py','python3']:['python3','python'];
  const python=candidates.find(p=>{const r=spawnSync(p,['--version'],{encoding:'utf8'});return r.status===0&&/Python 3\./.test(r.stdout||r.stderr||'')});
  assert.ok(python,'Python 3 is required for independent ZIP verification');
  const result=spawnSync(python,['-c',`import zipfile,sys
with zipfile.ZipFile(sys.argv[1]) as z:
 assert z.testzip() is None
 assert z.namelist()==['same.jpg','SAME (2).jpg','_विडियो.mp4','_CON'],z.namelist()
 assert z.read('same.jpg')==bytes([1,2,3,0,255])
 assert z.read('SAME (2).jpg')==b'other'
 assert z.read('_विडियो.mp4')==bytes([201])*(2*1024*1024+7)
 assert z.read('_CON')==b''
`,path],{encoding:'utf8'});
  assert.equal(result.status,0,result.stderr||result.error?.message||'Python ZipFile verification failed');
 }finally{rmSync(dir,{recursive:true,force:true})}
});
test('Empty or cancelled archive is rejected',async()=>{
 await assert.rejects(makeReceivedZip([]),/No files/);
 await assert.rejects(makeReceivedZip([{name:'a',blob:new Blob(['a'])}],{cancelled:()=>true}),/cancelled/);
 const used=new Set();assert.equal(uniqueZipName('a/b',used),'a_b');assert.equal(uniqueZipName('a_b',used),'a_b (2)');
});
