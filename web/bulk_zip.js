// Store-only ZIP32: keep existing file Blobs as parts, and read one bounded
// chunk at a time for CRC. No server, dependencies, compression or giant buffer.
const encoder=new TextEncoder();
const crcTable=Uint32Array.from({length:256},(_,n)=>{
 for(let j=0;j<8;j++)n=(n&1)?(0xedb88320^(n>>>1)):(n>>>1);
 return n>>>0;
});
export function uniqueZipName(name,used){
 let base=String(name||'file').replace(/[\\/:*?"<>|\x00-\x1f\x7f]/g,'_').replace(/^[. ]+|[. ]+$/g,'')||'file';
 if(/^(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\.|$)/i.test(base))base='_'+base;
 base=[...base].slice(0,160).join('');
 const dot=base.lastIndexOf('.'), stem=dot>0?base.slice(0,dot):base, ext=dot>0?base.slice(dot):'';
 let result=base,i=2;
 while(used.has(result.toLowerCase()))result=stem+' ('+(i++)+')'+ext;
 used.add(result.toLowerCase());return result;
}
function header(size){const bytes=new Uint8Array(size);return {bytes,view:new DataView(bytes.buffer)}}
const u16=(v,o,n)=>v.setUint16(o,n,true),u32=(v,o,n)=>v.setUint32(o,n,true);
export async function makeReceivedZip(files,{cancelled=()=>false,progress=()=>{}}={}){
 if(!files.length||files.length>65535)throw Error('No files or too many files.');
 const payload=[],directory=[],used=new Set();let offset=0,centralSize=0,done=0;
 for(const file of files){
  if(cancelled())throw Error('Download cancelled.');
  if(!(file.blob instanceof Blob)||file.blob.size>=0xffffffff)throw Error('File too large for this ZIP.');
  const name=encoder.encode(uniqueZipName(file.name,used)),size=file.blob.size;
  let crc=0xffffffff;
  for(let pos=0;pos<size;pos+=1024*1024){
   if(cancelled())throw Error('Download cancelled.');
   const chunk=new Uint8Array(await file.blob.slice(pos,pos+1024*1024).arrayBuffer());
   for(const b of chunk)crc=(crc>>>8)^crcTable[(crc^b)&255];
  }
  crc=(crc^0xffffffff)>>>0;
  const local=header(30),central=header(46);
  // Valid DOS date 1980-01-01; UTF-8 names, stored method, same size/CRC.
  u32(local.view,0,0x04034b50);u16(local.view,4,20);u16(local.view,6,0x800);u16(local.view,12,33);
  u32(local.view,14,crc);u32(local.view,18,size);u32(local.view,22,size);u16(local.view,26,name.length);
  u32(central.view,0,0x02014b50);u16(central.view,4,20);u16(central.view,6,20);u16(central.view,8,0x800);u16(central.view,14,33);
  u32(central.view,16,crc);u32(central.view,20,size);u32(central.view,24,size);u16(central.view,28,name.length);u32(central.view,42,offset);
  payload.push(local.bytes,name,file.blob);directory.push(central.bytes,name);
  offset+=30+name.length+size;centralSize+=46+name.length;
  if(offset+centralSize+22>=0xffffffff)throw Error('Files are too large for one ZIP.');
  progress(++done,files.length);
 }
 if(cancelled())throw Error('Download cancelled.');
 const end=header(22);u32(end.view,0,0x06054b50);u16(end.view,8,files.length);u16(end.view,10,files.length);u32(end.view,12,centralSize);u32(end.view,16,offset);
 return new Blob([...payload,...directory,end.bytes],{type:'application/zip'});
}
