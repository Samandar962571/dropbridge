import test from 'node:test';
import assert from 'node:assert/strict';
import {classifyPeer, roomMode} from '../web/network.js';
import {eligibleAutoTargets} from '../web/transfer.js';

const dc = {readyState: 'open'};
const pc = (...stats) => ({iceConnectionState: 'connected', connectionState: 'connected', getStats: async () => new Map(stats.map(s => [s.id, s]))});
const candidate = (id, type, address, extra={}) => ({id, type: id==='L' ? 'local-candidate' : 'remote-candidate', candidateType: type, address, ...extra});
const pair = (extra={}) => ({id:'P', type:'candidate-pair', state:'succeeded', localCandidateId:'L', remoteCandidateId:'R', currentRoundTripTime:0.0045, ...extra});
const transport = {id:'T', type:'transport', dtlsState:'connected', selectedCandidatePairId:'P'};
const classify = (l,r,extra={}) => classifyPeer(pc(transport, pair(extra), l,r),dc);

test('Chrome selected transport wins over unselected nominated routes', async () => {
  const stats = pc(transport, pair(), candidate('L','host','device-a.local'), candidate('R','host','192.168.1.14'),
    pair({id:'old', localCandidateId:'oldLocal', nominated:true}), candidate('oldLocal','relay','8.8.8.8'));
  assert.deepEqual(await classifyPeer(stats,dc), {kind:'local', label:'Local direct', rttMs:5});
});

test('verified private host addresses and mDNS count as local evidence', async () => {
  for (const address of ['10.0.0.2','172.20.1.7','192.168.5.2','169.254.0.4','127.0.0.1','fc00::1','fd12::3','fe80::2%wlan0','::1','::ffff:192.168.0.2','::ffff:c0a8:2','opaque.local.']) {
    assert.equal((await classify(candidate('L','host',address), candidate('R','host','192.168.1.7'))).kind,'local',address);
  }
  assert.equal((await classify(candidate('L','host',undefined,{ip:'10.0.0.2'}),candidate('R','host','other.local'))).kind,'local');
});

test('public, omitted, unspecified and carrier NAT addresses never imply local',async () => {
  for (const address of ['8.8.8.8','172.32.1.6','100.64.0.5','0.0.0.0','2001:4860::1','::','::ffff:8.8.8.8']) {
    assert.equal((await classify(candidate('L','host',address),candidate('R','host','other.local'))).kind,'direct',address);
  }
});

test('private peer-reflexive routes, server-reflexive routes and TURN are distinguished',async () => {
  assert.equal((await classify(candidate('L','host','192.168.1.2'),candidate('R','prflx','192.168.1.3'))).label,'Local direct');
  assert.equal((await classify(candidate('L','prflx','192.168.1.2'),candidate('R','prflx','8.8.8.8'))).label,'Online direct');
  assert.equal((await classify(candidate('L','host','192.168.1.2'),candidate('R','srflx','192.168.1.3'))).label,'Online direct');
  assert.equal((await classify(candidate('L','host',undefined),candidate('R','host','other.local'))).kind,'unknown');
  assert.equal((await classify(candidate('L','host','192.168.1.2'),candidate('R','relay','10.0.0.4'))).label,'TURN relay');
  assert.equal((await classify(candidate('L','relay','10.0.0.4'),candidate('R','host','192.168.1.2'))).kind,'relay');
});

test('older stats fallback: selected or uniquely nominated and succeeded', async () => {
  const l=candidate('L','host','10.0.0.1'), r=candidate('R','host','10.0.0.2');
  assert.equal((await classifyPeer(pc(pair({selected:true}),l,r),dc)).kind,'local');
  assert.equal((await classifyPeer(pc(pair({nominated:true}),l,r),dc)).kind,'local');
  assert.equal((await classifyPeer(pc(pair({nominated:true}),pair({id:'P2',nominated:true}),l,r),dc)).kind,'unknown');
  assert.equal((await classifyPeer(pc(pair({nominated:true,state:'in-progress'}),l,r),dc)).kind,'unknown');
  assert.equal((await classifyPeer(pc(pair(),l,r,{...transport,selectedCandidatePairId:'missing'}),dc)).kind,'unknown');
  assert.equal((await classifyPeer(pc(pair({nominated:true}),l,r,{...transport,dtlsState:'closed'}),dc)).kind,'unknown');
});

test('waiting routes and missing/failed stats do not fabricate a mode or RTT',async () => {
  assert.equal((await classifyPeer(null,null)).kind,'connecting');
  assert.equal((await classifyPeer(pc(),{readyState:'connecting'})).kind,'connecting');
  assert.equal((await classifyPeer({...pc(),iceConnectionState:'disconnected'},dc)).kind,'connecting');
  assert.deepEqual(await classifyPeer({getStats:async()=>{throw new Error('stats unavailable')}},dc), {kind:'unknown',label:'Direct route unverified',rttMs:null});
  assert.deepEqual(await classify(candidate('L','host','10.0.0.1'),candidate('R','host','10.0.0.2'),{currentRoundTripTime:undefined}),{kind:'local',label:'Local direct',rttMs:null});
});

test('room header advertises only confirmed and consistent routes', () => {
  assert.equal(roomMode([]),'Private room');
  assert.equal(roomMode([{kind:'connecting'}]),'Private room');
  assert.equal(roomMode([{kind:'unknown'}]),'Private room');
  assert.equal(roomMode(['local','local']),'Local mode');
  assert.equal(roomMode(['direct','direct']),'Online direct');
  assert.equal(roomMode(['relay','relay']),'Online relay');
  assert.equal(roomMode(['local','relay']),'Mixed mode');
  assert.equal(roomMode(['direct','relay']),'Mixed mode');
  assert.equal(roomMode(['local','unknown']),'Private room');
  assert.equal(roomMode(new Map([['device1',{kind:'local'}]])),'Local mode');
});


test('auto-send never widens explicit authenticated peer selection', () => {
 const a={id:'a',key:{}},b={id:'b',key:{}},pending={id:'c'};
 const peers=new Map([[a.id,a],[b.id,b],[pending.id,pending]]);
 assert.deepEqual(eligibleAutoTargets([a],new Set(['a']),peers),[a]);
 assert.deepEqual(eligibleAutoTargets([a,b],new Set(['a']),peers,true),[]);
 assert.deepEqual(eligibleAutoTargets([pending],new Set(['c']),peers),[]);
 assert.deepEqual(eligibleAutoTargets([{...a}],new Set(['a']),peers),[]);
 assert.deepEqual(eligibleAutoTargets([b],new Set(),peers,true),[]);
 assert.deepEqual(eligibleAutoTargets([a],new Set(),new Map([['a',a],['c',pending]]),true),[a]);
 assert.deepEqual(eligibleAutoTargets([a],new Set(),new Map([['a',a]])),[]);
});
