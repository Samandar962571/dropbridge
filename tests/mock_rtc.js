// In-process, ordered test transport. This is NOT a network or speed benchmark.
(() => {
 const bus=new BroadcastChannel('dropbridge-test-rtc-'+location.port);
 const links=new Map();
 class Channel extends EventTarget {
  constructor(owner){super();this.owner=owner;this.readyState='connecting';this.bufferedAmount=0;this.bufferedAmountLowThreshold=0}
  fire(type,event={}){const e=new Event(type);Object.assign(e,event);this.dispatchEvent(e);this['on'+type]?.(e)}
  open(){if(this.readyState!=='connecting')return;this.readyState='open';this.fire('open')}
  send(data){
   if(this.readyState!=='open')throw Error('closed');
   const copy=typeof data==='string'?data:data.buffer?data.buffer.slice(data.byteOffset,data.byteOffset+data.byteLength):data.slice(0);
   const size=typeof copy==='string'?copy.length:copy.byteLength;
   this.bufferedAmount+=size;
   bus.postMessage({to:this.owner.remote,type:'data',data:copy});
   setTimeout(()=>{const before=this.bufferedAmount;this.bufferedAmount=Math.max(0,before-size);
    if(before>this.bufferedAmountLowThreshold&&this.bufferedAmount<=this.bufferedAmountLowThreshold)this.fire('bufferedamountlow');
   },2);
  }
  close(){if(this.readyState==='closed')return;this.readyState='closed';this.fire('close')}
 }
 class PC {
  constructor(){this.id=crypto.randomUUID();this.remote=null;this.connectionState='new';this.iceConnectionState='new';links.set(this.id,this)}
  createDataChannel(){return this.channel=new Channel(this)}
  async createOffer(){return {type:'offer',sdp:this.id}}
  async createAnswer(){return {type:'answer',sdp:this.id}}
  async setLocalDescription(d){this.localDescription={...d,toJSON:()=>d}}
  async setRemoteDescription(d){
   this.remote=d.sdp;this.remoteDescription=d;
   if(d.type==='offer'){this.channel=new Channel(this);this.ondatachannel?.({channel:this.channel})}
   else {this.open();bus.postMessage({to:this.remote,type:'open'})}
  }
  async addIceCandidate(){}
  open(){this.connectionState='connected';this.iceConnectionState='connected';this.channel?.open();this.onconnectionstatechange?.()}
  async getStats(){return new Map([
   ['t',{id:'t',type:'transport',selectedCandidatePairId:'p'}],
   ['p',{id:'p',type:'candidate-pair',state:'succeeded',localCandidateId:'l',remoteCandidateId:'r',currentRoundTripTime:.001}],
   ['l',{id:'l',type:'local-candidate',candidateType:'host',address:'192.168.1.2'}],
   ['r',{id:'r',type:'remote-candidate',candidateType:'host',address:'192.168.1.3'}]
  ])}
  close(){links.delete(this.id);this.connectionState='closed';this.iceConnectionState='closed';this.channel?.close()}
 }
 bus.onmessage=({data:m})=>{const pc=links.get(m.to);if(!pc)return;
  if(m.type==='open')pc.open();else if(m.type==='data'&&pc.channel?.readyState==='open')pc.channel.fire('message',{data:m.data});
 };
 window.RTCPeerConnection=PC;
})();
