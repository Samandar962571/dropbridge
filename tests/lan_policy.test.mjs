import test from 'node:test';
import assert from 'node:assert/strict';
import {preferNativeLanRelay} from '../web/transfer.js';
test('local relay is confined to native LAN rooms and negotiated limits',()=>{
 const f=preferNativeLanRelay;
 assert.equal(f(true,true,128,256),true);
 assert.equal(f(true,true,256,256),true);
 assert.equal(f(true,true,Math.floor(434.9*1024*1024),1024*1024*1024),true);
 assert.equal(f(true,true,1024*1024*1024+1,1024*1024*1024),false);
 assert.equal(f(true,true,257,256),false);
 assert.equal(f(false,true,1,256),false);
 assert.equal(f(true,false,1,256),false);
 for(const size of [-1,NaN,Infinity,1.5])assert.equal(f(true,true,size,256),false);
 assert.equal(f(true,true,1,0),false);
});
