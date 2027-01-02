import asyncio, base64, json, hashlib, unittest, sys
from cryptography.hazmat.primitives import hashes,serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature
from xml.etree import ElementTree
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from aiohttp.test_utils import TestClient, TestServer
from aiohttp import WSServerHandshakeError, WSMsgType
from server import make_app, SERVER_STATE, ROOMS, BINARY_MAX, BytePacer, SHORT_CODES, SHORT_ATTEMPTS, TRUSTED_ROUTES, TRUSTED_ATTEMPTS, MIB, short_attempt, trusted_attempt
from unittest.mock import patch
import time

class RoomTests(unittest.IsolatedAsyncioTestCase):
 async def asyncSetUp(self):
  app=make_app();self.state=app[SERVER_STATE]
  self.client=TestClient(TestServer(app));await self.client.start_server()
  self.origin=str(self.client.make_url('/')).rstrip('/')
  self.sockets=[]
 async def asyncTearDown(self):
  for s in self.sockets:await s.close()
  await self.client.close()
 async def socket(self,kind,room,name):
  s=await self.client.ws_connect('/ws',headers={'Origin':self.origin});self.sockets.append(s)
  await s.send_json({'t':kind,'room':room,'name':name,'v':4});return s
 async def message(self,s,kind):
  for _ in range(10):
   m=await s.receive(timeout=2)
   self.assertEqual(m.type,WSMsgType.TEXT)
   d=json.loads(m.data)
   if d['t']==kind:return d
  self.fail(f'No {kind}')
 async def test_approval_and_target_isolation(self):
  room='a'*64;h=await self.socket('create',room,'Host')
  hid=(await self.message(h,'welcome'))['id'];await self.message(h,'roster')
  a=await self.socket('join',room,'Guest A');aid=(await self.message(a,'pending'))['id'];await self.message(h,'request')
  # An unapproved peer cannot inject data, approve itself, or discover member list.
  await a.send_json({'t':'relay','to':hid,'payload':'unapproved'})
  await a.send_bytes(hid.encode()+bytes([0xD2])+b'x'*50)
  await a.send_json({'t':'approve','to':aid})
  with self.assertRaises(asyncio.TimeoutError):await h.receive(timeout=.15)
  await h.send_json({'t':'approve','to':aid});await self.message(a,'welcome')
  await self.message(a,'roster');await self.message(h,'roster')
  b=await self.socket('join',room,'Guest B');bid=(await self.message(b,'pending'))['id'];await self.message(h,'request')
  await h.send_json({'t':'approve','to':bid});await self.message(b,'welcome');await self.message(b,'roster');await self.message(a,'roster');await self.message(h,'roster')
  await h.send_json({'t':'relay','to':aid,'payload':'ciphertext-only'})
  d=await self.message(a,'relay');self.assertEqual(d,{'t':'relay','from':hid,'payload':'ciphertext-only'})
  ciphertext=bytes([0xD2])+b'x'*100
  await h.send_bytes(aid.encode()+ciphertext)
  frame=await a.receive(timeout=2);self.assertEqual(frame.type, WSMsgType.BINARY);self.assertEqual(frame.data,hid.encode()+ciphertext)
  with self.assertRaises(asyncio.TimeoutError):await b.receive(timeout=.15)
  z=await self.socket('create','b'*64,'Other room');zid=(await self.message(z,'welcome'))['id'];await self.message(z,'roster')
  await a.send_json({'t':'relay','to':zid,'payload':'cross-room'})
  await a.send_bytes(zid.encode()+ciphertext)
  with self.assertRaises(asyncio.TimeoutError):await z.receive(timeout=.15)
  await a.send_json({'t':'kick','to':hid})
  await h.send_json({'t':'kick','to':aid});await self.message(a,'ended');await a.close()
  await self.message(b,'roster')
  await h.send_json({'t':'leave'});await self.message(b,'ended')
 async def test_bad_origin_invalid_room_and_health(self):
  with self.assertRaises(WSServerHandshakeError):await self.client.ws_connect('/ws',headers={'Origin':'https://untrusted.example'})
  s=await self.socket('join','invalid','test')
  self.assertEqual((await self.message(s,'error'))['message'],'Invalid room')
  old=await self.client.ws_connect('/ws',headers={'Origin':self.origin});self.sockets.append(old)
  await old.send_json({'t':'create','room':'e'*64,'name':'old'})
  self.assertIn('Refresh',(await self.message(old,'error'))['message'])
  r=await self.client.get('/health');self.assertEqual((await r.json())['version'],json.loads((Path(__file__).resolve().parents[1]/'package.json').read_text())['version'])
  r=await self.client.get('/config');self.assertEqual((await r.json())['relayFileLimit'],50*MIB)
  r=await self.client.get('/');self.assertIn("frame-ancestors 'none'",r.headers['Content-Security-Policy'])
  self.assertEqual(r.headers['Cache-Control'],'no-store')

 async def test_public_search_pages_and_crawler_files(self):
  origin='https://dropbridge-6oq8.onrender.com'
  for path in ('/','/guide'):
   r=await self.client.get(path)
   self.assertEqual(r.status,200)
   self.assertTrue(r.content_type.startswith('text/html'))
   self.assertNotIn('X-Robots-Tag',r.headers)
   page=await r.text()
   self.assertIn('<meta name="description"',page)
   self.assertIn(f'<link rel="canonical" href="{origin}{path}">',page)
   self.assertIn(f'<meta property="og:url" content="{origin}{path}">',page)
   self.assertIn('<meta name="twitter:card"',page)
   if path=='/': self.assertIn('href="/guide"',page)
   else: self.assertIn('href="/"',page)
  r=await self.client.get('/robots.txt')
  self.assertEqual(r.status,200);self.assertEqual(r.content_type,'text/plain')
  robots=await r.text()
  self.assertIn('Sitemap: '+origin+'/sitemap.xml',robots)
  self.assertNotIn('Disallow: /\n',robots)
  for path in ('/health','/config','/ws'):self.assertIn('Disallow: '+path,robots)
  r=await self.client.get('/sitemap.xml')
  self.assertEqual(r.status,200);self.assertEqual(r.content_type,'application/xml')
  xml=ElementTree.fromstring(await r.text())
  urls={e.text for e in xml.findall('.//{http://www.sitemaps.org/schemas/sitemap/0.9}loc')}
  self.assertEqual(urls,{origin+'/',origin+'/guide'})
  for path in ('/health','/config','/assets/index.html','/assets/guide.html'):
   r=await self.client.get(path);await r.read()
   self.assertEqual(r.status,200);self.assertEqual(r.headers.get('X-Robots-Tag'),'noindex')
  r=await self.client.get('/assets/style.css');self.assertEqual(r.status,200);await r.read()

 async def test_short_code_pending_scope_single_use_and_confirmation(self):
  room='c'*64;h=await self.socket('create',room,'Host')
  hid=(await self.message(h,'welcome'))['id'];await self.message(h,'roster')
  await h.send_json({'t':'short-create'})
  invite=await self.message(h,'short-code')
  code=invite['code'];pin=invite['pin'];self.assertRegex(code,r'^[0-9A-HJKMNP-TV-Z]{4}$');self.assertRegex(pin,r'^[0-9]{4}$');self.assertEqual(invite['expiresIn'],120)
  # Malformed key has no ability to consume a valid code.
  bad=await self.client.ws_connect('/ws',headers={'Origin':self.origin});self.sockets.append(bad)
  await bad.send_json({'t':'join-short','code':code,'pin':pin,'pub':'bad','name':'bad','v':4})
  self.assertIn('invalid', (await self.message(bad,'error'))['message'])
  self.assertIn((code,pin),self.state.short_codes)
  pub='B'+'a'*86
  for bad_pin in [None, '123', 1234, '0001' if pin!='0001' else '0002']:
   bad=await self.client.ws_connect('/ws',headers={'Origin':self.origin});self.sockets.append(bad)
   request={'t':'join-short','code':code,'pub':pub,'name':'bad','v':4}
   if bad_pin is not None: request['pin']=bad_pin
   await bad.send_json(request)
   self.assertIn('invalid',(await self.message(bad,'error'))['message'])
   self.assertIn((code,pin),self.state.short_codes)
  guest=await self.client.ws_connect('/ws',headers={'Origin':self.origin});self.sockets.append(guest)
  await guest.send_json({'t':'join-short','code':code.lower(),'pin':pin,'pub':pub,'name':'Guest','v':4})
  pending=await self.message(guest,'pending');gid=pending['id']
  self.assertEqual(pending,{'t':'pending','id':gid,'room':room,'hostId':hid,'short':True})
  self.assertEqual(await self.message(h,'request'),{'t':'request','id':gid,'name':'Guest','short':True,'pub':pub})
  self.assertNotIn((code,pin),self.state.short_codes)
  reused=await self.client.ws_connect('/ws',headers={'Origin':self.origin});self.sockets.append(reused)
  await reused.send_json({'t':'join-short','code':code,'pin':pin,'pub':pub,'name':'Replay','v':4})
  self.assertIn('expired',(await self.message(reused,'error'))['message'])
  # Host cannot approve quick guest before a shaped ready frame.
  await h.send_json({'t':'approve','to':gid})
  with self.assertRaises(asyncio.TimeoutError): await guest.receive(timeout=.1)
  # Pending guests cannot inject normal ciphertext, and only the host may send handshake material.
  await guest.send_json({'t':'relay','to':hid,'payload':'unapproved'})
  await guest.send_json({'t':'short-key','to':hid,'payload':{'ready':True}})
  with self.assertRaises(asyncio.TimeoutError): await h.receive(timeout=.1)
  await h.send_json({'t':'short-key','to':gid,'payload':{'pub':pub}})
  self.assertEqual(await self.message(guest,'short-key'),{'t':'short-key','from':hid,'payload':{'pub':pub}})
  await h.send_json({'t':'short-key','to':gid,'payload':{'wrapped':'encrypted-in-test'}})
  self.assertEqual((await self.message(guest,'short-key'))['payload'],{'wrapped':'encrypted-in-test'})
  await guest.send_json({'t':'short-key','to':hid,'payload':{'ready':'encrypted-ready'}})
  self.assertEqual(await self.message(h,'short-key'),{'t':'short-key','from':gid,'payload':{'ready':'encrypted-ready'}})
  await h.send_json({'t':'approve','to':gid});await self.message(guest,'welcome')
  await self.message(guest,'roster');await self.message(h,'roster')
  await h.send_json({'t':'short-create'});latest=await self.message(h,'short-code')
  # Expired codes cannot create pending members.
  self.state.short_codes[(latest['code'],latest['pin'])]=(room,time.monotonic()-1)
  stale=await self.client.ws_connect('/ws',headers={'Origin':self.origin});self.sockets.append(stale)
  await stale.send_json({'t':'join-short','code':latest['code'],'pin':latest['pin'],'pub':pub,'name':'Expired','v':4})
  self.assertIn('expired',(await self.message(stale,'error'))['message'])

 async def test_short_code_collision_pins_disambiguate(self):
  rooms=['e'*64,'f'*64]
  hosts=[]
  for i,room in enumerate(rooms):
   h=await self.socket('create',room,'Host '+str(i))
   hid=(await self.message(h,'welcome'))['id'];await self.message(h,'roster')
   hosts.append((h,hid))
  with patch('server.secrets.choice',return_value='A'),patch('server.secrets.randbelow',side_effect=[7,7,42]):
   for h,_ in hosts:
    await h.send_json({'t':'short-create'})
    invite=await self.message(h,'short-code')
    self.assertEqual(invite['code'],'AAAA')
    self.assertIn(invite['pin'],['0007','0042'])
  self.assertEqual(self.state.short_codes[('AAAA','0007')][0],rooms[0])
  self.assertEqual(self.state.short_codes[('AAAA','0042')][0],rooms[1])
  guest=await self.client.ws_connect('/ws',headers={'Origin':self.origin});self.sockets.append(guest)
  await guest.send_json({'t':'join-short','code':'AAAA','pin':'0042','pub':'B'+'a'*86,'name':'Guest','v':4})
  pending=await self.message(guest,'pending')
  self.assertEqual(pending['room'],rooms[1]);self.assertEqual(pending['hostId'],hosts[1][1])
  await self.message(hosts[1][0],'request')
  self.assertIn(('AAAA','0007'),self.state.short_codes)
  self.assertNotIn(('AAAA','0042'),self.state.short_codes)
  with self.assertRaises(asyncio.TimeoutError): await hosts[0][0].receive(timeout=.1)

 async def test_quick_code_rate_limit(self):
  for i in range(12):
   s=await self.client.ws_connect('/ws',headers={'Origin':self.origin});self.sockets.append(s)
   await s.send_json({'t':'join-short','code':'ABCD','pin':'1234','pub':'B'+'a'*86,'name':'test','v':4})
   self.assertIn('invalid',(await self.message(s,'error'))['message'])
  s=await self.client.ws_connect('/ws',headers={'Origin':self.origin});self.sockets.append(s)
  await s.send_json({'t':'join-short','code':'ABCD','pin':'1234','pub':'B'+'a'*86,'name':'test','v':4})
  self.assertIn('Too many',(await self.message(s,'error'))['message'])

 async def approved_resumable(self, h, room, name='Phone'):
  g=await self.client.ws_connect('/ws',headers={'Origin':self.origin});self.sockets.append(g)
  await g.send_json({'t':'join','room':room,'name':name,'resume':True,'v':4})
  pending=await self.message(g,'pending')
  self.assertNotIn('resumeToken',pending)
  await self.message(h,'request')
  await h.send_json({'t':'approve','to':pending['id']})
  welcome=await self.message(g,'welcome')
  self.assertEqual(welcome['id'],pending['id'])
  self.assertRegex(welcome['resumeToken'],r'^[A-Za-z0-9_-]{43}$')
  self.assertEqual(welcome['resumeGrace'],300)
  await self.message(g,'roster');await self.message(h,'roster')
  return g,welcome
 async def resume_socket(self,room,previous,token,kind='resume'):
  g=await self.client.ws_connect('/ws',headers={'Origin':self.origin});self.sockets.append(g)
  await g.send_json({'t':kind,'room':room,'peer':previous,'token':token,'v':4})
  return g
 async def test_approved_resume_rotates_token_fresh_peer_and_rejects_replays(self):
  room='1'*64;h=await self.socket('create',room,'Host')
  hid=(await self.message(h,'welcome'))['id'];await self.message(h,'roster')
  g,welcome=await self.approved_resumable(h,room);gid=welcome['id'];token=welcome['resumeToken']
  # Forged credential and cross-room use fail, even with valid room and peer IDs.
  for rid,credential in ((room,'A'*43),('2'*64,token)):
   bad=await self.resume_socket(rid,gid,credential)
   await self.message(bad,'resume-rejected')
  await g.close()
  away=await self.message(h,'roster')
  self.assertEqual(away['peers'],[{'id':hid,'name':'Host','host':True}])
  self.assertEqual(away['away'],[{'id':gid,'name':'Phone'}])
  restored=await self.resume_socket(room,gid,token)
  fresh=await self.message(restored,'welcome')
  self.assertNotEqual(gid,fresh['id']);self.assertNotEqual(token,fresh['resumeToken'])
  self.assertEqual((await self.message(h,'roster')).get('away',[]),[])
  await self.message(restored,'roster')
  await restored.send_json({'t':'ping'});await self.message(restored,'pong')
  await restored.send_json({'t':'relay','to':hid,'payload':'new ciphertext'})
  self.assertEqual(await self.message(h,'relay'),{'t':'relay','from':fresh['id'],'payload':'new ciphertext'})
  replay=await self.resume_socket(room,gid,token);await self.message(replay,'resume-rejected')
  # A stale active socket is also replaceable (mobile can keep it half-open).
  again=await self.resume_socket(room,fresh['id'],fresh['resumeToken'])
  newer=await self.message(again,'welcome')
  self.assertNotEqual(newer['id'],fresh['id'])
  await self.message(restored,'ended');await self.message(h,'roster');await self.message(again,'roster')
  await again.send_json({'t':'leave'});await self.message(h,'roster')
  rejected=await self.resume_socket(room,newer['id'],newer['resumeToken']);await self.message(rejected,'resume-rejected')
 async def test_resume_away_kick_expiry_cancel_and_host_end(self):
  room='3'*64;h=await self.socket('create',room,'Host')
  await self.message(h,'welcome');await self.message(h,'roster')
  for mode in ('kick','expire','cancel','host-end'):
   g,welcome=await self.approved_resumable(h,room);gid=welcome['id'];token=welcome['resumeToken']
   await g.close();await self.message(h,'roster')
   if mode=='kick':
    await h.send_json({'t':'kick','to':gid});self.assertEqual((await self.message(h,'roster')).get('away',[]),[])
   elif mode=='expire':
    self.state.rooms[room]['away'][gid]['expires']=time.monotonic()-1
   elif mode=='cancel':
    await self.resume_socket(room,gid,token,'resume-cancel');self.assertEqual((await self.message(h,'roster')).get('away',[]),[])
   else:
    await h.send_json({'t':'leave'})
    for _ in range(100):
     if room not in self.state.rooms:break
     await asyncio.sleep(.01)
   resumed=await self.resume_socket(room,gid,token);await self.message(resumed,'resume-rejected')
   if mode=='expire': self.assertEqual((await self.message(h,'roster')).get('away',[]),[])
 async def test_unapproved_or_legacy_guest_cannot_resume(self):
  room='4'*64;h=await self.socket('create',room,'Host')
  await self.message(h,'welcome');await self.message(h,'roster')
  pending=await self.client.ws_connect('/ws',headers={'Origin':self.origin});self.sockets.append(pending)
  await pending.send_json({'t':'join','room':room,'name':'Not approved','v':4,'resume':True})
  p=await self.message(pending,'pending');await self.message(h,'request')
  self.assertNotIn('resumeToken',p)
  forged=await self.resume_socket(room,p['id'],'X'*43);await self.message(forged,'resume-rejected')
  await pending.close();await self.message(h,'roster')
  self.assertFalse(self.state.rooms[room]['away'])
  legacy=await self.socket('join',room,'Old client');gid=(await self.message(legacy,'pending'))['id'];await self.message(h,'request')
  await h.send_json({'t':'approve','to':gid});self.assertNotIn('resumeToken',await self.message(legacy,'welcome'))
  await self.message(h,'roster');await self.message(legacy,'roster')
  await legacy.close();await self.message(h,'roster')
  self.assertFalse(self.state.rooms[room]['away'])

 async def test_trusted_pin_requires_handle_stable_signature_pin_and_fresh_challenge(self):
  def b64(raw):return base64.urlsafe_b64encode(raw).decode().rstrip("=")
  def pub(key):return b64(key.public_key().public_bytes(serialization.Encoding.X962,serialization.PublicFormat.UncompressedPoint))
  def sig(key,c):
   message=("DropBridge/device/v1|"+c["room"]+"|"+c["guest"]+"|"+c["host"]+"|"+c["nonce"]+"|short|"+c["pair"]).encode()
   r,s=decode_dss_signature(key.sign(message,ec.ECDSA(hashes.SHA256())))
   return b64(r.to_bytes(32,"big")+s.to_bytes(32,"big"))
  stable=ec.generate_private_key(ec.SECP256R1());attacker=ec.generate_private_key(ec.SECP256R1());ephemeral=pub(ec.generate_private_key(ec.SECP256R1()))
  handle='9'*64;room='5'*64;h=await self.socket('create',room,'Host');hid=(await self.message(h,'welcome'))['id'];await self.message(h,'roster')
  await h.send_json({'t':'trusted-register','payload':{'pairs':[{'handle':handle,'guestPub':pub(stable)}]}})
  pin=(await self.message(h,'trusted-pin'))['pin']
  await h.send_json({'t':'short-create'});invite=await self.message(h,'short-code')
  self.assertIn(handle,self.state.trusted_routes)
  async def challenge(hdl,attempt_pin):
   socket=await self.client.ws_connect('/ws',headers={'Origin':self.origin});self.sockets.append(socket)
   await socket.send_json({'t':'join-trusted','v':4,'handle':hdl,'pin':attempt_pin,'pub':ephemeral,'name':'Guest','resume':True})
   c=await self.message(socket,'trusted-challenge');self.assertEqual(set(c),{'t','challenge'})
   self.assertEqual(c['challenge']['room'],hdl);self.assertNotIn(room,json.dumps(c))
   return socket,c['challenge']
  async def reject(hdl,attempt_pin,key,replay=None):
   socket,c=await challenge(hdl,attempt_pin);await socket.send_json({'t':'trusted-auth','signature':replay or sig(key,c)})
   self.assertIn('unavailable',(await self.message(socket,'error'))['message'])
   return sig(key,c)
  wrong_pin='0000' if pin!='0000' else '0001'
  old=await reject(handle,wrong_pin,stable)
  await reject(handle,pin,attacker)
  await reject(handle,pin,stable,replay=old)
  await reject('8'*64,pin,stable)
  self.assertIn((invite['code'],invite['pin']),self.state.short_codes)
  g,c=await challenge(handle,pin);await g.send_json({'t':'trusted-auth','signature':sig(stable,c)})
  pending=await self.message(g,'pending');self.assertTrue(pending['trusted']);self.assertEqual(pending['room'],room)
  request=await self.message(h,'request');self.assertTrue(request['trusted']);self.assertEqual(request['handle'],handle)
  self.assertEqual(request['devicePub'],pub(stable));self.assertEqual(request['pub'],ephemeral)
  self.assertIn((invite['code'],invite['pin']),self.state.short_codes) # trusted PIN never consumes manual code
  await g.send_json({'t':'relay','to':hid,'payload':'not approved'})
  await h.send_json({'t':'approve','to':pending['id']})
  with self.assertRaises(asyncio.TimeoutError):await g.receive(timeout=.1)
  await h.send_json({'t':'deny','to':pending['id']});await self.message(g,'ended');await self.message(h,'roster')
  # Same dedicated PIN can serve another remembered guest without regeneration.
  other=ec.generate_private_key(ec.SECP256R1());other_handle='7'*64
  await h.send_json({'t':'trusted-register','payload':{'pairs':[{'handle':handle,'guestPub':pub(stable)},{'handle':other_handle,'guestPub':pub(other)}]}})
  self.assertEqual((await self.message(h,'trusted-pin'))['pin'],pin)
  other_guest,c=await challenge(other_handle,pin);await other_guest.send_json({'t':'trusted-auth','signature':sig(other,c)})
  other_pending=await self.message(other_guest,'pending');await self.message(h,'request')
  await h.send_json({'t':'deny','to':other_pending['id']});await self.message(other_guest,'ended');await self.message(h,'roster')
  # Rotation changes the dedicated PIN without changing registered identities.
  await h.send_json({'t':'trusted-pin-rotate'});changed=(await self.message(h,'trusted-pin'))['pin'];self.assertNotEqual(changed,pin)
  await reject(handle,pin,stable)
  await h.send_json({'t':'trusted-register','payload':{'pairs':[]}})
  self.assertEqual((await self.message(h,'trusted-pin'))['pin'],changed)
  self.assertNotIn(handle,self.state.trusted_routes)
  await reject(handle,changed,stable)
  await h.send_json({'t':'trusted-register','payload':{'pairs':[{'handle':handle,'guestPub':pub(stable)}]}})
  await self.message(h,'trusted-pin');self.assertIn(handle,self.state.trusted_routes)
  await h.send_json({'t':'leave'})
  for _ in range(100):
   if handle not in self.state.trusted_routes:break
   await asyncio.sleep(.01)
  self.assertNotIn(handle,self.state.trusted_routes)

 @patch.dict("os.environ", {"DROPBRIDGE_LAN_MODE":"0"})
 async def test_native_lan_state_allows_binary_burst_without_process_env(self):
  # Native Windows sets LAN mode on ServerState, not on the process.
  app=make_app(lan_mode=True,stun_url="",relay_bytes_per_minute=32*60*MIB,
               relay_global_bytes_per_minute=64*60*MIB)
  async with TestClient(TestServer(app)) as client:
   origin=str(client.make_url('/')).rstrip('/')
   async def connect(kind,name):
    ws=await client.ws_connect('/ws',headers={'Origin':origin})
    await ws.send_json({'t':kind,'room':'f'*64,'name':name,'v':4})
    return ws
   async def message(ws,kind):
    for _ in range(12):
     m=await ws.receive(timeout=4)
     self.assertEqual(m.type,WSMsgType.TEXT)
     data=json.loads(m.data)
     if data['t']==kind:return data
     if data['t'] in ('error','ended'):self.fail(str(data))
    self.fail('Missing '+kind)
   h=await connect('create','Host');hid=(await message(h,'welcome'))['id'];await message(h,'roster')
   g=await connect('join','Guest');gid=(await message(g,'pending'))['id'];await message(h,'request')
   await h.send_json({'t':'approve','to':gid});await message(g,'welcome')
   await message(g,'roster');await message(h,'roster')
   # Exercise the frame-count boundary and actual 48 KiB encrypted chunks.
   frames=[hid.encode()+bytes([0xD2])+b'x'*49,
           hid.encode()+bytes([0xD2])+b'x'*(BINARY_MAX-25)]
   counts=[400,320]
   async def receive():
    for frame,count in zip(frames,counts):
     expected=gid.encode()+frame[24:]
     for _ in range(count):
      m=await h.receive(timeout=5)
      self.assertEqual(m.type,WSMsgType.BINARY, str(m.data)[:100])
      self.assertEqual(m.data,expected)
   async def send_frames():
    for frame,count in zip(frames,counts):
     for _ in range(count):await g.send_bytes(frame)
   await asyncio.gather(send_frames(),receive())
   await g.send_json({'t':'ping'});await message(g,'pong')
   await g.close();await h.close()

 async def test_relay_paces_without_dropping(self):
  room='d'*64;h=await self.socket('create',room,'Host')
  hid=(await self.message(h,'welcome'))['id'];await self.message(h,'roster')
  guests=[]
  for name in ['A','B']:
   g=await self.socket('join',room,name);gid=(await self.message(g,'pending'))['id'];await self.message(h,'request')
   await h.send_json({'t':'approve','to':gid});await self.message(g,'welcome')
   await self.message(g,'roster');await self.message(h,'roster')
   for old,_ in guests: await self.message(old,'roster')
   guests.append((g,gid))
  payload=bytes([0xD2])+b'x'*(BINARY_MAX-25)
  # 64 full chunks per recipient = >6 MiB total, more than 2 MiB burst.
  # Read while sending to avoid unnecessary receiver transport buffering.
  async def receive(g):
   for i in range(64):
    m=await g.receive(timeout=10)
    self.assertEqual(m.type,WSMsgType.BINARY);self.assertEqual(m.data,hid.encode()+payload)
  async def send():
   for i in range(64):
    for _,gid in guests: await h.send_bytes(gid.encode()+payload)
  started=time.monotonic()
  await asyncio.gather(send(),*(receive(g) for g,_ in guests))
  elapsed=time.monotonic()-started
  # Default 2MiB/s after 2MiB burst. No "limited" message and no loss.
  self.assertGreater(elapsed,1.5)
  with self.assertRaises(asyncio.TimeoutError): await h.receive(timeout=.1)

class PacingTests(unittest.TestCase):
 def test_distributed_pin_guess_limit(self):
  SHORT_ATTEMPTS.clear()
  try:
   now=time.monotonic()
   for i in range(12): self.assertTrue(short_attempt(str(i),'ABCD',now))
   self.assertFalse(short_attempt('new address','abcd',now))
   self.assertTrue(short_attempt('new address','ABCE',now))
   self.assertTrue(short_attempt('new address','ABCD',now+61))
  finally:
   SHORT_ATTEMPTS.clear()

 def test_two_50_mib_transfers_fit_over_time(self):
  sender=BytePacer(120*MIB,2*MIB);shared=BytePacer(480*MIB,8*MIB)
  now=max(sender.updated,shared.updated)
  elapsed=0.0
  left=50*MIB
  while left:
   data=min(left,48*1024);left-=data
   # Each recipient carries the complete binary frame including peer prefix, nonce and tag.
   for _ in range(2):
    size=data+24+21+12+16
    delay=max(sender.reserve(size,now),shared.reserve(size,now))
    self.assertGreaterEqual(delay,0); self.assertLess(delay,.1)
    now+=delay;elapsed+=delay
  self.assertGreater(elapsed,48)
  self.assertLess(elapsed,51)

if __name__=='__main__':unittest.main()
